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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DownloadCacheTest {

    private val fileUris = ConcurrentHashMap<String, Uri>()

    @BeforeEach
    fun installTestApplication() {
        // Keep real UniFile directory listing and real protobuf I/O. Only Android's URI conversion
        // needs a JVM stand-in, shared by serialization and deserialization for exact root equality.
        mockkStatic(Uri::class)
        every { Uri.fromFile(any()) } answers { fileUri(firstArg()) }
        every { Uri.parse(any()) } answers { fileUri(File(URI(firstArg<String>()))) }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    private fun fileUri(file: File): Uri {
        val text = file.toURI().toASCIIString()
        return fileUris.computeIfAbsent(text) {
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
    fun `archive suffixes on directories remain part of the logical key across restart and removal`(
        @TempDir tempDir: File,
    ) = runTest {
        val fixture = CacheFixture(tempDir)
        val manga = fixture.manga
        val chapters = listOf("Blocked", "Blocked.zip", "Book", "Old", "Stage_tmp")
            .mapIndexed { index, name -> Chapter.create().copy(id = index.toLong(), name = name, url = "/$name") }
        fixture.addChapters("Blocked.zip", "Blocked.cbz", "Stage_tmp")
        File(fixture.mangaDirectory, "Book.zip").createNewFile()
        File(fixture.mangaDirectory, "Old.cbz").createNewFile()
        File(fixture.mangaDirectory, "Blocked.zip_tmp").createNewFile()

        repeat(2) {
            val cache = fixture.cache(backgroundScope)
            assertTrue(cache.awaitReady())
            assertEquals(setOf(1L, 2L, 3L), cache.getDownloadedChapterIds(chapters, manga.title, manga.source))
            assertFalse(cache.isChapterDownloaded("Blocked", null, "/Blocked", manga.title, manga.source, false))
            assertTrue(cache.isChapterDownloaded("Blocked.zip", null, "/Blocked.zip", manga.title, manga.source, false))
            cache.removeChapter(chapters.first(), manga)
            cache.removeChapters(listOf(chapters.first()), manga)
            assertEquals(setOf(1L, 2L, 3L), cache.getDownloadedChapterIds(chapters, manga.title, manga.source))
            persistDebouncedIndex()
        }
        fixture.verifyFullScans(1)
    }

    @Test
    fun `old retry snapshot cannot turn a blocked destination into a completed chapter`(
        @TempDir tempDir: File,
    ) = runTest {
        val fixture = CacheFixture(tempDir)
        val manga = fixture.manga
        fixture.addChapters("Blocked.zip")
        val oldCache = fixture.cache(backgroundScope)
        assertTrue(oldCache.awaitReady())
        // Reproduce the additional logical key previously published by a retry on a folder.
        oldCache.addChapter("Blocked", fixture.mangaUniFile, manga)
        persistDebouncedIndex()
        assertTrue(fixture.indexFile.renameTo(File(fixture.indexFile.parentFile, "dl_index_cache_v3")))

        val reopened = fixture.cache(backgroundScope)
        assertTrue(reopened.awaitReady())
        assertFalse(reopened.isChapterDownloaded("Blocked", null, "/Blocked", manga.title, manga.source, false))
        fixture.verifyFullScans(2)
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
                fixture.readIndex().scanComplete,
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

    @ParameterizedTest
    @ValueSource(strings = ["source-null", "source-throw", "novel-null", "novel-throw"])
    fun `child listing failure is contained and keeps the persisted snapshot`(
        failure: String,
        @TempDir tempDir: File,
    ) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")
        val uncaught = mutableListOf<Throwable>()
        val scope = cacheScope(uncaught)
        val cache = fixture.cache(scope) { testScheduler.currentTime }
        try {
            assertTrue(cache.awaitReady())
            persistDebouncedIndex()
            fixture.addChapters("three")
            fixture.listingFailure = failure

            cache.invalidateCache()
            runCurrent()
            assertFalse(cache.awaitReady())
            runCurrent()
            assertTrue(uncaught.isEmpty(), "Recoverable child failure escaped: $uncaught")
            assertTrue(scope.isActive)
            assertEquals(2, cache.getDownloadCount(fixture.manga))
            persistDebouncedIndex()
            assertTrue(fixture.indexFile.exists())
            assertTrue(fixture.invalidationMarker.exists())
            val retained = fixture.readIndex()
            assertEquals(false, retained.scanComplete)
            assertEquals(setOf("one", "two"), retained.sourceDirs.values.single().mangaDirs.values.single().chapterDirs)

            // Explicit readiness retries immediately, without waiting out automatic admission.
            fixture.listingFailure = null
            assertTrue(cache.awaitReady())
            assertEquals(3, cache.getDownloadCount(fixture.manga))
            persistDebouncedIndex()
            assertEquals(true, fixture.readIndex().scanComplete)
            assertFalse(fixture.invalidationMarker.exists())
            assertTrue(uncaught.isEmpty(), "Retry escaped: $uncaught")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `observer feedback admits one automatic retry per failure cooldown`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        fixture.failScan = true
        val uncaught = mutableListOf<Throwable>()
        val scope = cacheScope(uncaught)
        val cache = fixture.cache(scope) { testScheduler.currentTime }
        val observer = scope.launch {
            // The cap keeps this regression bounded even if the feedback loop is reintroduced.
            // Do not await all 12 events: a healthy implementation deliberately emits fewer.
            cache.changes.take(12).collect { cache.getDownloadCounts(listOf(fixture.manga)) }
        }
        try {
            runCurrent()
            assertTrue(observer.isActive)
            assertEquals(2, fixture.rootQueries) // Construction and one failed attempt, not two scans.
            fixture.verifyFullScans(1)

            repeat(4) {
                cache.getDownloadCount(fixture.manga)
                cache.getTotalDownloadCount()
                cache.getDownloadCounts(emptyList())
                cache.isChapterDownloaded("one", null, "/one", fixture.manga.title, fixture.manga.source, false)
            }
            runCurrent()
            assertEquals(2, fixture.rootQueries)
            advanceTimeBy(DOWNLOAD_CACHE_FAILURE_RETRY_MILLIS - 1)
            cache.getTotalDownloadCount()
            runCurrent()
            assertEquals(2, fixture.rootQueries)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, fixture.rootQueries, "A cooldown is admission, not a polling timer")
            cache.getTotalDownloadCount()
            runCurrent()
            assertEquals(3, fixture.rootQueries)
            fixture.verifyFullScans(2)
            assertTrue(observer.isActive)
            assertFalse(fixture.indexFile.exists())

            fixture.failScan = false
            assertTrue(cache.awaitReady())
            runCurrent()
            assertEquals(1, cache.getDownloadCount(fixture.manga))
            assertEquals(4, fixture.rootQueries)
            fixture.verifyFullScans(3)
            persistDebouncedIndex()
            assertEquals(true, fixture.readIndex().scanComplete)
            assertTrue(uncaught.isEmpty(), "Observer retry escaped: $uncaught")
        } finally {
            observer.cancelAndJoin()
            scope.cancel()
        }
    }

    @Test
    fun `unavailable source snapshot is throttled without becoming fresh`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        fixture.sourcesAvailable = false
        val uncaught = mutableListOf<Throwable>()
        val scope = cacheScope(uncaught)
        val cache = fixture.cache(scope) { testScheduler.currentTime }
        val observer = scope.launch {
            cache.changes.take(12).collect { cache.getDownloadCounts(emptyList()) }
        }
        try {
            runCurrent()
            assertTrue(observer.isActive)
            fixture.verifyFullScans(1)
            assertEquals(1, fixture.rootQueries) // Only construction; there was no source map to scan.
            assertEquals(0, fixture.rootListings)
            assertFalse(fixture.indexFile.exists())

            // Even an explicit unsuccessful attempt is not success/freshness and does not loop.
            assertFalse(cache.awaitReady())
            runCurrent()
            fixture.verifyFullScans(2)
            assertTrue(observer.isActive)
            fixture.sourcesAvailable = true
            assertTrue(cache.awaitReady())
            runCurrent()
            fixture.verifyFullScans(3)
            assertEquals(1, fixture.rootListings)
            assertEquals(1, cache.getDownloadCount(fixture.manga))
            persistDebouncedIndex()
            assertEquals(true, fixture.readIndex().scanComplete)
            assertTrue(uncaught.isEmpty(), "Unavailable sources escaped: $uncaught")
        } finally {
            observer.cancelAndJoin()
            scope.cancel()
        }
    }

    @Test
    fun `explicit retries bypass cooldown and coalesce with an active scan`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")
        fixture.failScan = true
        val cache = fixture.cache(backgroundScope) { testScheduler.currentTime }
        cache.getTotalDownloadCount()
        runCurrent()
        fixture.verifyFullScans(1)
        fixture.failScan = false
        val barrier = fixture.blockFullScan()
        val readiness = List(8) { async { cache.awaitReady() } }
        val counts = async(Dispatchers.IO) {
            barrier.entered.await()
            try {
                assertTrue(readiness.none { it.isCompleted })
                repeat(8) { cache.getDownloadCounts(listOf(fixture.manga)) }
            } finally {
                barrier.release()
            }
        }
        try {
            runCurrent()
            assertTrue(barrier.entered.isCompleted)
            counts.await()
            readiness.forEach { assertTrue(it.await()) }
            fixture.verifyFullScans(2)
            assertEquals(3, fixture.rootQueries)
            assertEquals(1, fixture.rootListings)
            assertEquals(2, cache.getDownloadCount(fixture.manga))
        } finally {
            barrier.release()
            counts.cancel()
            readiness.forEach { it.cancel() }
        }
    }

    @Test
    fun `invalidation retries immediately after a failed automatic scan`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val cache = fixture.cache(backgroundScope) { testScheduler.currentTime }
        assertTrue(cache.awaitReady())
        fixture.failScan = true
        cache.invalidateCache()
        runCurrent()
        fixture.verifyFullScans(2)

        fixture.failScan = false
        fixture.addChapters("two")
        cache.invalidateCache()
        runCurrent()
        // Verify automatic work before awaitReady could hide a failed admission reset.
        fixture.verifyFullScans(3)
        assertEquals(2, cache.getDownloadCount(fixture.manga))
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()
        assertEquals(true, fixture.readIndex().scanComplete)
        assertFalse(fixture.invalidationMarker.exists())
    }

    @ParameterizedTest
    @ValueSource(strings = ["source-cancel", "novel-cancel"])
    fun `cancelled scan neither publishes nor delays the next automatic attempt`(
        failure: String,
        @TempDir tempDir: File,
    ) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val cache = fixture.cache(backgroundScope) { testScheduler.currentTime }
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()
        fixture.addChapters("two")
        fixture.listingFailure = failure
        cache.invalidateCache()
        runCurrent()
        fixture.verifyFullScans(2)
        assertTrue(fixture.invalidationMarker.exists())
        persistDebouncedIndex()
        assertEquals(false, fixture.readIndex().scanComplete)
        assertEquals(1, fixture.readIndex().sourceDirs.values.single().mangaDirs.values.single().chapterDirs.size)

        fixture.listingFailure = null
        cache.getDownloadCounts(listOf(fixture.manga))
        runCurrent()
        fixture.verifyFullScans(3)
        assertEquals(2, cache.getDownloadCount(fixture.manga))
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()
        assertFalse(fixture.invalidationMarker.exists())
    }

    @Test
    fun `cancelled old generation error cannot throttle its replacement`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val uncaught = mutableListOf<Throwable>()
        val scope = cacheScope(uncaught)
        val cache = fixture.cache(scope) { testScheduler.currentTime }
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()
        fixture.addChapters("two")
        val barrier = fixture.blockNovelScanAndFailOnce()
        cache.invalidateCache()
        val oldReadiness = async { cache.awaitReady() }
        val invalidation = async(Dispatchers.IO) {
            barrier.entered.await()
            try {
                cache.invalidateCache()
            } finally {
                // Simulate a blocking provider returning IOException after it was cancelled.
                barrier.release()
            }
        }
        try {
            runCurrent()
            assertTrue(barrier.entered.isCompleted)
            invalidation.await()
            assertFalse(oldReadiness.await())
            runCurrent()
            fixture.verifyFullScans(3)
            assertEquals(2, cache.getDownloadCount(fixture.manga))
            assertTrue(cache.awaitReady())
            persistDebouncedIndex()
            assertEquals(true, fixture.readIndex().scanComplete)
            assertFalse(fixture.invalidationMarker.exists())
            assertTrue(uncaught.isEmpty(), "Superseded scan escaped: $uncaught")
        } finally {
            barrier.release()
            invalidation.cancel()
            oldReadiness.cancel()
            scope.cancel()
        }
    }

    @Test
    fun `new novel in a complete source persists without another full scan`(@TempDir tempDir: File) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one")
        val cache = fixture.cache(backgroundScope)
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()
        val (novel, directory) = fixture.createNovel("New novel", "first")
        val observer = backgroundScope.launch {
            cache.changes.take(12).collect { cache.getDownloadCounts(listOf(fixture.manga, novel)) }
        }
        try {
            runCurrent()
            cache.addChapter("first", directory, novel)
            runCurrent()
            assertTrue(cache.awaitReady())
            assertEquals(1, cache.getDownloadCount(novel))
            assertEquals(1, fixture.rootListings)
            fixture.verifyFullScans(1)
            persistDebouncedIndex()
            val stored = fixture.readIndex()
            assertEquals(true, stored.scanComplete)
            assertEquals(setOf("first"), stored.sourceDirs.values.single().mangaDirs.getValue(novel.title).chapterDirs)

            // Prove the new complete snapshot is reused, rather than hiding a second walk behind
            // the same final count. External changes still wait for normal expiry/invalidation.
            val physicalChapter = File(File(fixture.sourceDirectory, novel.title), "first")
            assertTrue(physicalChapter.delete())
            assertFalse(physicalChapter.exists())
            val reopened = fixture.cache(backgroundScope)
            assertTrue(reopened.awaitReady())
            assertEquals(1, reopened.getDownloadCount(novel))
            assertEquals(1, fixture.rootListings)
            fixture.verifyFullScans(1)
        } finally {
            observer.cancelAndJoin()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `novel addition never promotes an unscanned or legacy snapshot`(
        legacy: Boolean,
        @TempDir tempDir: File,
    ) = runTest {
        val fixture = CacheFixture(tempDir)
        fixture.addChapters("one", "two")
        if (legacy) fixture.writeLegacyPartialIndex("one")
        val cache = fixture.cache(backgroundScope)
        val (novel, directory) = fixture.createNovel("New novel", "first")

        // No getter/full scan has run: this is only app mutation plus disk initialization.
        cache.addChapter("first", directory, novel)
        persistDebouncedIndex()
        fixture.verifyFullScans(0)
        assertEquals(0, fixture.rootListings)
        assertEquals(false, fixture.readIndex().scanComplete)

        val reopened = fixture.cache(backgroundScope)
        assertTrue(reopened.awaitReady())
        assertEquals(2, reopened.getDownloadCount(fixture.manga))
        assertEquals(1, reopened.getDownloadCount(novel))
        fixture.verifyFullScans(1)
        persistDebouncedIndex()
        assertEquals(true, fixture.readIndex().scanComplete)

        val complete = fixture.cache(backgroundScope)
        assertTrue(complete.awaitReady())
        fixture.verifyFullScans(1)
        assertEquals(1, fixture.rootListings)
    }

    @Test
    fun `adding a missing source keeps its partial index incomplete until reconciliation`(
        @TempDir tempDir: File,
    ) = runTest {
        val fixture = CacheFixture(tempDir)
        assertTrue(fixture.sourceDirectory.deleteRecursively())
        val cache = fixture.cache(backgroundScope)
        assertTrue(cache.awaitReady())
        persistDebouncedIndex()
        assertTrue(fixture.readIndex().sourceDirs.isEmpty())

        fixture.addChapters("one", "two")
        cache.addChapter("two", fixture.mangaUniFile, fixture.manga)
        persistDebouncedIndex()
        fixture.verifyFullScans(1)
        val partial = fixture.readIndex()
        assertEquals(false, partial.scanComplete)
        assertEquals(setOf("two"), partial.sourceDirs.values.single().mangaDirs.values.single().chapterDirs)

        val reopened = fixture.cache(backgroundScope)
        assertTrue(reopened.awaitReady())
        assertEquals(2, reopened.getDownloadCount(fixture.manga))
        fixture.verifyFullScans(2)
        assertEquals(2, fixture.rootListings)
        persistDebouncedIndex()
        assertEquals(true, fixture.readIndex().scanComplete)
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

    private fun TestScope.cacheScope(uncaught: MutableList<Throwable>): CoroutineScope = CoroutineScope(
        SupervisorJob() + StandardTestDispatcher(testScheduler) +
            CoroutineExceptionHandler { _, error -> uncaught += error },
    )

    private class CacheFixture(tempDir: File) {
        private val cacheDirectory = File(tempDir, "cache").apply { mkdirs() }
        val downloadsDirectory = File(tempDir, "downloads").apply { mkdirs() }
        val sourceDirectory = File(downloadsDirectory, SOURCE_NAME).apply { mkdirs() }
        val mangaDirectory = File(sourceDirectory, MANGA_NAME).apply { mkdirs() }
        private val rawMangaDirectory = requireNotNull(UniFile.fromFile(mangaDirectory))
        val mangaUniFile = spyk(rawMangaDirectory)
        private val rawSourceDirectory = requireNotNull(UniFile.fromFile(sourceDirectory))
        private val sourceUniFile = spyk(rawSourceDirectory)
        private val rawDownloadsDirectory = requireNotNull(UniFile.fromFile(downloadsDirectory))
        private val downloadsUniFile = spyk(rawDownloadsDirectory)
        val manga = Manga.create().copy(source = SOURCE_ID, title = MANGA_NAME, isNovel = true)

        val indexFile = File(cacheDirectory, INDEX_FILE_NAME)
        val invalidationMarker = File(cacheDirectory, INVALIDATION_FILE_NAME)

        @Volatile
        var failScan = false

        @Volatile
        var listingFailure: String? = null

        var sourcesAvailable = true
        var rootQueries = 0
            private set
        var rootListings = 0
            private set

        private val source = mockk<CatalogueSource>(relaxed = true) {
            every { id } returns SOURCE_ID
        }
        private val sourceManager = mockk<SourceManager> {
            every { isInitialized } returns MutableStateFlow(true)
            every { getAll() } answers { if (sourcesAvailable) listOf(source) else emptyList() }
            every { getStubSources() } returns emptyList()
            every { get(SOURCE_ID) } returns source
        }
        private val provider = spyk(DownloadProvider(mockk(), mockk(), LibraryPreferences(InMemoryPreferenceStore()))) {
            every { getSourceDirName(source) } returns SOURCE_NAME
            every { getMangaDirName(any()) } answers { firstArg() }
            every { findSourceDir(source) } returns sourceUniFile
        }
        private val storageManager = mockk<StorageManager>(relaxed = true) {
            every { changes } returns MutableSharedFlow()
            every { getDownloadsDirectory() } answers {
                rootQueries++
                if (failScan) null else downloadsUniFile
            }
        }
        private val context = mockk<Context> {
            every { cacheDir } returns cacheDirectory
        }

        init {
            every { downloadsUniFile.listFiles() } answers { listSources() }
            every { sourceUniFile.listFiles() } answers {
                listDirectory("source", rawSourceDirectory)
                    ?.map { if (it.name == MANGA_NAME) mangaUniFile else it }
                    ?.toTypedArray()
            }
            every { mangaUniFile.listFiles() } answers { listDirectory("novel", rawMangaDirectory) }
        }

        private fun listSources(): Array<UniFile>? {
            rootListings++
            return rawDownloadsDirectory.listFiles()
                ?.map { if (it.name == SOURCE_NAME) sourceUniFile else it }
                ?.toTypedArray()
        }

        private fun listDirectory(level: String, directory: UniFile): Array<UniFile>? = when (listingFailure) {
            "$level-null" -> null
            "$level-throw" -> throw IOException("Download listing failed")
            "$level-cancel" -> throw CancellationException("Download listing cancelled")
            else -> directory.listFiles()
        }

        fun addChapters(vararg names: String) {
            names.forEach { File(mangaDirectory, it).mkdirs() }
        }

        fun blockFullScan(): ScanBarrier {
            val barrier = ScanBarrier()
            every { downloadsUniFile.listFiles() } answers {
                val files = listSources()
                barrier.pause()
                files
            }
            return barrier
        }

        fun blockNovelScanAndFailOnce(): ScanBarrier {
            val barrier = ScanBarrier()
            val firstAttempt = AtomicBoolean(true)
            every { mangaUniFile.listFiles() } answers {
                if (firstAttempt.getAndSet(false)) {
                    barrier.pause()
                    throw IOException("Cancelled provider returned a listing error")
                }
                rawMangaDirectory.listFiles()
            }
            return barrier
        }

        fun verifyFullScans(expected: Int) {
            verify(exactly = expected) { sourceManager.getAll() }
        }

        fun cache(scope: CoroutineScope, monotonicTimeMillis: () -> Long = { 0L }) = DownloadCache(
            context = context,
            provider = provider,
            sourceManager = sourceManager,
            storageManager = storageManager,
            scope = scope,
            monotonicTimeMillis = monotonicTimeMillis,
        )

        fun createNovel(title: String, vararg chapters: String): Pair<Manga, UniFile> {
            val directory = File(sourceDirectory, title).apply { mkdirs() }
            chapters.forEach { File(directory, it).mkdirs() }
            return manga.copy(id = 2L, title = title) to requireNotNull(UniFile.fromFile(directory))
        }

        private val protoBuf = ProtoBuf {
            serializersModule = SerializersModule {
                @Suppress("UNCHECKED_CAST")
                contextual(UniFile::class, UniFileAsStringSerializer(context) as KSerializer<UniFile>)
            }
        }

        fun readIndex(): RootDirectory = protoBuf.decodeFromByteArray(RootDirectory.serializer(), indexFile.readBytes())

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
            indexFile.writeBytes(protoBuf.encodeToByteArray(legacy))
        }

        private companion object {
            const val SOURCE_ID = 72L
            const val SOURCE_NAME = "Test source"
            const val MANGA_NAME = "Test novel"
            const val INDEX_FILE_NAME = DOWNLOAD_CACHE_FILE_NAME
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
