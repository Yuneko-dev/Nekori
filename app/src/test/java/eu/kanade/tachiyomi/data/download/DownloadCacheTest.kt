package eu.kanade.tachiyomi.data.download

import android.app.Application
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.CatalogueSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DownloadCacheTest {

    private lateinit var previousInjekt: InjektScope
    private val fileUris = mutableMapOf<String, Uri>()

    @BeforeEach
    fun installTestApplication() {
        previousInjekt = Injekt
        Injekt = InjektScope(DefaultRegistrar()).also { it.addSingleton<Application>(mockk(relaxed = true)) }
        // Keep real UniFile directory listing and real protobuf I/O. Only Android's URI conversion
        // needs a JVM stand-in, shared by serialization and deserialization for exact root equality.
        mockkStatic(Uri::class)
        every { Uri.fromFile(any()) } answers { fileUri(firstArg()) }
        every { Uri.parse(any()) } answers { fileUri(File(URI(firstArg<String>()))) }
    }

    @AfterEach
    fun restoreInjekt() {
        unmockkStatic(Uri::class)
        Injekt = previousInjekt
    }

    private fun fileUri(file: File): Uri {
        val text = file.toURI().toASCIIString()
        return fileUris.getOrPut(text) {
            mockk<Uri>().also { uri ->
                every { uri.toString() } returns text
                every { uri.scheme } returns "file"
                every { uri.path } returns file.absolutePath
                every { uri.pathSegments } returns
                    file.absolutePath.split(File.separatorChar).filter(String::isNotEmpty)
            }
        }
    }

    @Test
    fun `completed new-format index remains authoritative on cold start`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")

        val first = fixture.cache(backgroundScope)
        assertTrue(first.awaitReady())
        persistDebouncedIndex()
        assertTrue(fixture.indexFile.exists())

        // A recent complete snapshot is deliberately trusted at cold start; periodic renewal still
        // handles out-of-band filesystem changes after the existing one-hour cache interval.
        File(fixture.mangaDirectory, "two").deleteRecursively()
        val reopened = fixture.cache(backgroundScope)

        assertTrue(reopened.awaitReady())
        assertEquals(2, reopened.getDownloadCount(fixture.manga))
    }

    @Test
    fun `legacy index without completeness marker forces one full scan`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")
        fixture.writeLegacyPartialIndex("one")

        val cache = fixture.cache(backgroundScope)

        assertTrue(cache.awaitReady())
        assertEquals(2, cache.getDownloadCount(fixture.manga))
        persistDebouncedIndex()
        assertFalse(fixture.invalidationMarker.exists())
    }

    @Test
    fun `invalidation survives restart before the debounced writer runs`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")

        val firstScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val first = fixture.cache(firstScope)
        assertTrue(first.awaitReady())
        persistDebouncedIndex()
        assertTrue(fixture.indexFile.exists())

        // Simulate process death before the asynchronous invalidation scan or debounced write runs.
        File(fixture.mangaDirectory, "three").mkdirs()
        first.invalidateCache()
        assertTrue(fixture.indexFile.exists())
        assertTrue(fixture.invalidationMarker.exists())
        firstScope.cancel()

        val reopened = fixture.cache(backgroundScope)

        assertTrue(reopened.awaitReady())
        assertEquals(3, reopened.getDownloadCount(fixture.manga))
        persistDebouncedIndex()
        assertFalse(fixture.invalidationMarker.exists())
        assertTrue(fixture.indexFile.exists())
    }

    @Test
    fun `legacy rescan persists a complete index for later cold starts`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")
        fixture.writeLegacyPartialIndex("one")

        val cache = fixture.cache(backgroundScope)
        assertTrue(cache.awaitReady())
        assertEquals(2, cache.getDownloadCount(fixture.manga))
        persistDebouncedIndex()
        assertTrue(fixture.indexFile.exists())

        // Re-open a brand-new-format complete index and check the actual decoded contents.
        val reopened = fixture.cache(backgroundScope)
        assertTrue(reopened.awaitReady())
        assertEquals(2, reopened.getDownloadCount(fixture.manga))
    }

    @Test
    fun `chapter mutation reaches disk before the complete index is reused`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val cache = fixture.cache(backgroundScope)
        assertTrue(cache.awaitReady())

        File(fixture.mangaDirectory, "two").mkdirs()
        cache.addChapter("two", fixture.mangaUniFile, fixture.manga)
        persistDebouncedIndex()

        val reopened = fixture.cache(backgroundScope)
        assertTrue(reopened.awaitReady())
        assertEquals(2, reopened.getDownloadCount(fixture.manga))
    }

    @Test
    fun `failed full scan keeps invalidation marker and retries next time`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val cache = fixture.cache(backgroundScope)
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()

        cache.invalidateCache()
        assertTrue(fixture.invalidationMarker.exists())
        fixture.failScan = true
        runCurrent()
        assertFalse(cache.awaitReady())
        assertTrue(fixture.invalidationMarker.exists())

        fixture.failScan = false
        assertTrue(cache.awaitReady())
        assertEquals(1, cache.getDownloadCount(fixture.manga))
        persistDebouncedIndex()
        assertFalse(fixture.invalidationMarker.exists())
    }

    @Test
    fun `invalidation during blocked scan retains snapshot until retry`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val cache = fixture.cache(backgroundScope)
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()

        fixture.addChapters("two")
        val barrier = fixture.blockFullScan()
        cache.invalidateCache()
        val supersededReadiness = async { cache.awaitReady() }
        val invalidation = async(Dispatchers.IO) {
            barrier.entered.await()
            try {
                // Invalidate while real directory enumeration is in flight, then make the
                // replacement scan fail so a stale publication cannot be hidden by its success.
                fixture.failScan = true
                cache.invalidateCache()
            } finally {
                barrier.release()
            }
        }

        try {
            runCurrent()
            assertTrue(barrier.entered.isCompleted)
            invalidation.await()
            assertFalse(supersededReadiness.await())
            assertFalse(cache.awaitReady())
            assertEquals(1, cache.getDownloadCount(fixture.manga))
            persistDebouncedIndex()
            assertTrue(fixture.invalidationMarker.exists())
            assertEquals(
                false,
                ProtoBuf.decodeFromByteArray(RootDirectory.serializer(), fixture.indexFile.readBytes()).scanComplete,
            )

            fixture.failScan = false
            assertTrue(cache.awaitReady())
            assertEquals(2, cache.getDownloadCount(fixture.manga))
            persistDebouncedIndex()
            assertFalse(fixture.invalidationMarker.exists())

            val reopened = fixture.cache(backgroundScope)
            assertTrue(reopened.awaitReady())
            assertEquals(2, reopened.getDownloadCount(fixture.manga))
        } finally {
            barrier.release()
            invalidation.cancel()
        }
    }

    @Test
    fun `concurrent readiness and count requests share one blocked full scan`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")
        val cache = fixture.cache(backgroundScope)
        val barrier = fixture.blockFullScan()
        val readiness = List(8) { async { cache.awaitReady() } }
        val counts = async(Dispatchers.IO) {
            barrier.entered.await()
            try {
                assertTrue(readiness.none { it.isCompleted })
                repeat(8) {
                    assertEquals(0, cache.getDownloadCount(fixture.manga))
                    assertEquals(0, cache.getTotalDownloadCount())
                }
                assertFalse(fixture.indexFile.exists())
            } finally {
                barrier.release()
            }
        }

        try {
            runCurrent()
            assertTrue(barrier.entered.isCompleted)
            counts.await()
            readiness.forEach { assertTrue(it.await()) }
            assertEquals(2, cache.getDownloadCount(fixture.manga))
            fixture.verifyFullScans(1)
            persistDebouncedIndex()

            val reopened = fixture.cache(backgroundScope)
            assertTrue(reopened.awaitReady())
            assertEquals(2, reopened.getDownloadCount(fixture.manga))

            // A complete persisted index remains usable when the storage provider becomes
            // temporarily unavailable after startup; no unnecessary second scan is attempted.
            fixture.failScan = true
            assertTrue(reopened.awaitReady())
            fixture.verifyFullScans(1)
        } finally {
            barrier.release()
            counts.cancel()
        }
    }

    /**
     * Guards the cold-start fix without forbidding later source-list observation: initialization
     * alone must not schedule a disk scan or re-index the persisted tree.
     */
    @Test
    fun `does not scan or subscribe to the source list during construction`(@TempDir tempDir: File) = runTest {
        val storageManager = mockk<StorageManager>(relaxed = true) {
            every { changes } returns MutableSharedFlow()
            every { getDownloadsDirectory() } returns null
        }
        val sourceManager = mockk<SourceManager>(relaxed = true)

        DownloadCache(
            context = mockk<Context>(relaxed = true) { every { cacheDir } returns tempDir },
            provider = mockk(relaxed = true),
            sourceManager = sourceManager,
            storageManager = storageManager,
            scope = backgroundScope,
        )
        runCurrent()

        verify(exactly = 0) { sourceManager.sources }
        // One read initializes the root; a second would mean construction started a scan.
        verify(exactly = 1) { storageManager.getDownloadsDirectory() }
    }

    private suspend fun TestScope.persistDebouncedIndex() {
        advanceTimeBy(1_000)
        runCurrent()
    }

    private class CacheFixture(tempDir: File) {
        private val cacheDirectory = File(tempDir, "cache").apply { mkdirs() }
        val downloadsDirectory = File(tempDir, "downloads").apply { mkdirs() }
        val sourceDirectory = File(downloadsDirectory, SOURCE_NAME).apply { mkdirs() }
        val mangaDirectory = File(sourceDirectory, MANGA_NAME).apply { mkdirs() }
        val mangaUniFile = requireNotNull(UniFile.fromFile(mangaDirectory))
        val manga = Manga.create().copy(source = SOURCE_ID, title = MANGA_NAME, isNovel = true)

        val indexFile = File(cacheDirectory, INDEX_FILE_NAME)
        val invalidationMarker = File(cacheDirectory, INVALIDATION_FILE_NAME)

        @Volatile
        var failScan = false

        private val source = mockk<CatalogueSource>(relaxed = true) {
            every { id } returns SOURCE_ID
        }
        private val sourceManager = mockk<SourceManager> {
            every { isInitialized } returns MutableStateFlow(true)
            every { getAll() } returns listOf(source)
            every { getStubSources() } returns emptyList()
            every { get(SOURCE_ID) } returns source
        }
        private val provider = mockk<DownloadProvider>(relaxed = true) {
            every { getSourceDirName(source) } returns SOURCE_NAME
            every { getMangaDirName(MANGA_NAME) } returns MANGA_NAME
        }
        private val storageManager = mockk<StorageManager>(relaxed = true) {
            every { changes } returns MutableSharedFlow()
            every { getDownloadsDirectory() } answers {
                if (failScan) null else UniFile.fromFile(downloadsDirectory)
            }
        }
        private val context = mockk<Context> {
            every { cacheDir } returns cacheDirectory
        }

        fun addChapters(vararg names: String) {
            names.forEach { File(mangaDirectory, it).mkdirs() }
        }

        fun blockFullScan(): ScanBarrier {
            val barrier = ScanBarrier()
            val directory = requireNotNull(UniFile.fromFile(downloadsDirectory))
            val blockedDirectory = spyk(directory)
            every { blockedDirectory.listFiles() } answers {
                val files = directory.listFiles()
                barrier.pause()
                files
            }
            every { storageManager.getDownloadsDirectory() } answers {
                if (failScan) null else blockedDirectory
            }
            return barrier
        }

        fun verifyFullScans(expected: Int) {
            verify(exactly = expected) { sourceManager.getAll() }
        }

        fun cache(scope: CoroutineScope) = DownloadCache(
            context = context,
            provider = provider,
            sourceManager = sourceManager,
            storageManager = storageManager,
            scope = scope,
        )

        fun writeLegacyPartialIndex(chapter: String) {
            val legacy = RootDirectory(
                dir = UniFile.fromFile(downloadsDirectory),
                sourceDirs = mapOf(
                    SOURCE_ID to SourceDirectory(
                        dir = UniFile.fromFile(sourceDirectory),
                        mangaDirs = mapOf(
                            MANGA_NAME to MangaDirectory(
                                dir = UniFile.fromFile(mangaDirectory),
                                chapterDirs = mutableSetOf(chapter),
                            ),
                        ),
                    ),
                ),
                // Pre-marker cache files omitted this field and could contain only addChapter's
                // partial tree. The decoder must treat that as incomplete.
                scanComplete = null,
            )
            indexFile.writeBytes(ProtoBuf.encodeToByteArray(legacy))
        }

        private companion object {
            const val SOURCE_ID = 72L
            const val SOURCE_NAME = "Test source"
            const val MANGA_NAME = "Test novel"
            const val INDEX_FILE_NAME = "dl_index_cache_v3"
            const val INVALIDATION_FILE_NAME = DOWNLOAD_CACHE_INVALIDATION_FILE_NAME
        }
    }

    private class ScanBarrier {
        val entered = CompletableDeferred<Unit>()
        private val released = CountDownLatch(1)

        fun pause() {
            entered.complete(Unit)
            check(released.await(10, TimeUnit.SECONDS)) { "Timed out waiting to release download directory scan" }
        }

        fun release() = released.countDown()
    }
}
