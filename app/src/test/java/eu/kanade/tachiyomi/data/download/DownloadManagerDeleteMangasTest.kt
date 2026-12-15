package eu.kanade.tachiyomi.data.download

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
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.manga.model.Manga
import java.io.IOException

class DownloadManagerDeleteMangasTest {
    @ParameterizedTest
    @ValueSource(strings = ["null", "throw"])
    fun `an unavailable source listing fails without dropping cache entries`(failure: String) = runTest {
        val fixture = Fixture()
        if (failure == "null") {
            every { fixture.sourceDir.listFiles() } returns null
        } else {
            every { fixture.sourceDir.listFiles() } throws IOException("provider disconnected")
        }

        assertFalse(fixture.manager.deleteMangas(listOf(fixture.manga(1)), fixture.source))

        coVerify(exactly = 0) { fixture.cache.removeMangas(any()) }
        coVerify(exactly = 0) { fixture.cache.awaitReady() }
        verify(exactly = 0) { fixture.sourceDir.delete() }
    }

    @Test
    fun `source lookup failure is not reported as an absent successful download`() = runTest {
        val fixture = Fixture()
        every { fixture.provider.findSourceDir(fixture.source) } throws IOException("lookup refused")

        assertFalse(fixture.manager.deleteMangas(listOf(fixture.manga(1)), fixture.source))

        coVerify(exactly = 0) { fixture.cache.removeMangas(any()) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["false", "throw"])
    fun `only the successfully deleted subset is removed from cache`(failure: String) = runTest {
        val fixture = Fixture()
        val mangas = (1L..3L).map(fixture::manga)
        val directories = mangas.map { fixture.directory(it.title) }
        every { fixture.sourceDir.listFiles() } returns directories.toTypedArray()
        if (failure == "false") {
            every { directories[1].delete() } returns false
        } else {
            every { directories[1].delete() } throws IOException("delete refused")
        }

        assertFalse(fixture.manager.deleteMangas(mangas, fixture.source))

        coVerify(exactly = 1) { fixture.cache.removeMangas(listOf(mangas[0], mangas[2])) }
        coVerify(exactly = 1) { fixture.downloader.removeMangasFromQueue(mangas) }
        directories.forEach { directory -> verify(exactly = 1) { directory.delete() } }
        verify(exactly = 1) { fixture.sourceDir.listFiles() }
        verify(exactly = 0) { fixture.sourceDir.delete() }
        coVerify(exactly = 0) { fixture.cache.awaitReady() }
    }

    @Test
    fun `complete success honors removeQueued false and lists the source only once`() = runTest {
        val fixture = Fixture()
        val mangas = listOf(fixture.manga(1), fixture.manga(2))
        val directories = mangas.map { fixture.directory(it.title) }
        every { fixture.sourceDir.listFiles() } returns directories.toTypedArray()

        assertTrue(fixture.manager.deleteMangas(mangas, fixture.source, removeQueued = false))

        coVerify(exactly = 1) { fixture.cache.removeMangas(mangas) }
        coVerify(exactly = 0) { fixture.downloader.removeMangasFromQueue(any()) }
        verify(exactly = 1) { fixture.sourceDir.listFiles() }
        verify(exactly = 0) { fixture.provider.findMangaDir(any(), any()) }
        verify(exactly = 0) { fixture.sourceDir.delete() }
    }

    @ParameterizedTest
    @CsvSource("false, 0, false", "true, 2, false", "true, 0, true")
    fun `a missing directory needs a ready cache and a confirmed zero count`(
        ready: Boolean,
        count: Int,
        expectedSuccess: Boolean,
    ) = runTest {
        val fixture = Fixture()
        val manga = fixture.manga(1)
        coEvery { fixture.cache.awaitReady() } returns ready
        every { fixture.cache.getDownloadCount(manga) } returns count

        val deleted = fixture.manager.deleteMangas(listOf(manga), fixture.source)

        if (expectedSuccess) assertTrue(deleted) else assertFalse(deleted)
        coVerify(exactly = 1) { fixture.cache.awaitReady() }
        verify(exactly = if (ready) 1 else 0) { fixture.cache.getDownloadCount(manga) }
        coVerify(exactly = 1) {
            fixture.cache.removeMangas(if (expectedSuccess) listOf(manga) else emptyList())
        }
    }

    @Test
    fun `a null source directory does not bypass cache readiness`() = runTest {
        val fixture = Fixture()
        every { fixture.provider.findSourceDir(fixture.source) } returns null
        coEvery { fixture.cache.awaitReady() } returns false

        assertFalse(fixture.manager.deleteMangas(listOf(fixture.manga(1)), fixture.source))

        coVerify(exactly = 1) { fixture.cache.awaitReady() }
        verify(exactly = 0) { fixture.cache.getDownloadCount(any()) }
        coVerify(exactly = 1) { fixture.cache.removeMangas(emptyList()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `distinct directory names resolving to the same URI share one checked delete`(deleteSucceeds: Boolean) =
        runTest {
            val fixture = Fixture()
            val mangas = listOf(fixture.manga(1), fixture.manga(2))
            val first = fixture.directory(mangas[0].title, uri = "content://downloads/same-document")
            val alias = fixture.directory(mangas[1].title, uri = "content://downloads/same-document")
            every { first.delete() } returns deleteSucceeds
            every { alias.delete() } throws AssertionError("A resolved URI must not be deleted twice")
            every { fixture.sourceDir.listFiles() } returns arrayOf(first, alias)

            val result = fixture.manager.deleteMangas(mangas, fixture.source)

            if (deleteSucceeds) assertTrue(result) else assertFalse(result)
            verify(exactly = 1) { first.delete() }
            verify(exactly = 0) { alias.delete() }
            coVerify(exactly = 1) {
                fixture.cache.removeMangas(if (deleteSucceeds) mangas else emptyList())
            }
        }

    @Test
    fun `foreign source rows fail the batch but cannot erase the successful matching subset`() = runTest {
        val fixture = Fixture()
        val matching = fixture.manga(1)
        val foreign = fixture.manga(2).copy(source = 99L)
        val directory = fixture.directory(matching.title)
        every { fixture.sourceDir.listFiles() } returns arrayOf(directory)

        assertFalse(fixture.manager.deleteMangas(listOf(matching, foreign), fixture.source))

        coVerify(exactly = 1) { fixture.downloader.removeMangasFromQueue(listOf(matching)) }
        coVerify(exactly = 1) { fixture.cache.removeMangas(listOf(matching)) }
        verify(exactly = 0) { fixture.provider.getMangaDirName(foreign.title) }
    }

    @Test
    fun `empty input is a dependency free success while foreign only input is a failure`() = runTest {
        val fixture = Fixture()

        assertTrue(fixture.manager.deleteMangas(emptyList(), fixture.source))
        assertFalse(fixture.manager.deleteMangas(listOf(fixture.manga(1).copy(source = 99L)), fixture.source))

        verify { fixture.provider wasNot Called }
        verify { fixture.downloader wasNot Called }
        verify { fixture.cache wasNot Called }
    }

    @Test
    fun `source listing cancellation is propagated rather than converted to failure`() = runTest {
        val fixture = Fixture()
        val cancellation = CancellationException("cancel listing")
        every { fixture.sourceDir.listFiles() } throws cancellation

        assertSame(
            cancellation,
            assertThrows<CancellationException> {
                fixture.manager.deleteMangas(listOf(fixture.manga(1)), fixture.source)
            },
        )

        coVerify(exactly = 0) { fixture.cache.removeMangas(any()) }
    }

    @Test
    fun `delete cancellation stops later directories and leaves cache reconciliation to retry`() = runTest {
        val fixture = Fixture()
        val mangas = (1L..3L).map(fixture::manga)
        val directories = mangas.map { fixture.directory(it.title) }
        val cancellation = CancellationException("cancel delete")
        every { fixture.sourceDir.listFiles() } returns directories.toTypedArray()
        every { directories[1].delete() } throws cancellation

        assertSame(
            cancellation,
            assertThrows<CancellationException> { fixture.manager.deleteMangas(mangas, fixture.source) },
        )

        verify(exactly = 1) { directories[0].delete() }
        verify(exactly = 0) { directories[2].delete() }
        coVerify(exactly = 0) { fixture.cache.removeMangas(any()) }
    }

    @Test
    fun `caller cancelled by the last provider delete cannot publish successful cache removal`() = runTest {
        val fixture = Fixture()
        val manga = fixture.manga(1)
        val directory = fixture.directory(manga.title)
        every { fixture.sourceDir.listFiles() } returns arrayOf(directory)
        val deletion = async {
            val caller = currentCoroutineContext().job
            every { directory.delete() } answers {
                caller.cancel()
                true
            }
            fixture.manager.deleteMangas(listOf(manga), fixture.source)
        }

        assertThrows<CancellationException> { deletion.await() }

        verify(exactly = 1) { directory.delete() }
        coVerify(exactly = 0) { fixture.cache.removeMangas(any()) }
    }

    private class Fixture {
        val provider = mockk<DownloadProvider>()
        val cache = mockk<DownloadCache>()
        val downloader = mockk<Downloader>()
        val source = mockk<Source> { every { id } returns 72L }
        val sourceDir = mockk<UniFile>()
        private val directoryUris = mutableMapOf<String, Uri>()

        // Follow the reader tests' real-method/field-injection convention. Constructing the unrelated
        // Downloader starts global restore/notification jobs; only those collaborators are replaced.
        val manager = mockk<DownloadManager>().also { manager ->
            mapOf("provider" to provider, "cache" to cache, "downloader" to downloader).forEach { (name, value) ->
                DownloadManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(manager, value)
            }
            coEvery { manager.deleteMangas(any(), any(), any()) } coAnswers { callOriginal() }
        }

        init {
            every { provider.findSourceDir(source) } returns sourceDir
            every { provider.getMangaDirName(any()) } answers { firstArg() }
            every { sourceDir.listFiles() } returns emptyArray()
            coEvery { downloader.removeMangasFromQueue(any()) } just Runs
            coEvery { cache.removeMangas(any()) } just Runs
        }

        fun manga(id: Long): Manga = Manga.create().copy(
            id = id,
            source = 72L,
            title = "Novel $id",
            url = "raw//$id#chapter",
            isNovel = true,
        )

        fun directory(name: String, uri: String = "content://downloads/$name"): UniFile {
            val directoryUri = directoryUris.getOrPut(uri) { mockk() }
            return mockk {
                every { this@mockk.name } returns name
                every { this@mockk.uri } returns directoryUri
                every { delete() } returns true
            }
        }
    }
}
