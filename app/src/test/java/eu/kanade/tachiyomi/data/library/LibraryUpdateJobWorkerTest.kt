package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.library.model.LibraryMangaForUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import java.io.File
import java.util.UUID
import kotlin.time.Instant

class LibraryUpdateJobWorkerTest {
    @TempDir
    lateinit var cacheDir: File

    private val workId = UUID.randomUUID()
    private val graph = mockk<AppGraph>(relaxed = true)
    private val context = mockk<Context>(moreInterfaces = arrayOf(GraphProvider::class)) {
        every { applicationContext } returns this@mockk
        every { (this@mockk as GraphProvider<*>).graph } returns graph
    }
    private val preferences = LibraryPreferences(InMemoryPreferenceStore())
    private val sourcesReady = MutableStateFlow(true)
    private val queued = mutableListOf<Long>()
    private val ids = LongArray(501) { it + 1L }

    @BeforeEach
    fun setUp() {
        mockkStatic("eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt")
        coEvery { any<CoroutineWorker>().setForegroundSafely() } just Runs
        val wm = mockk<WorkManager>()
        every { context.workManager } returns wm
        every { wm.getWorkInfoByIdFlow(workId) } returns flowOf(null)
        every { context.cacheDir } returns cacheDir
        every { graph.sourceManager.isInitialized } returns sourcesReady
        every { graph.libraryPreferences } returns preferences
        val interval = FetchInterval(mockk())
        every { graph.fetchInterval } returns interval
        coEvery { graph.getLibraryManga.awaitForUpdate() } returns listOf(entry(1), entry(2), entry(999))
        // Observe the real queue after all filters, stopping at the favorite check before network work.
        coEvery { graph.getManga.isFavorite(capture(queued)) } returns false
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt")
    }

    @Test
    fun `only a general update reaches the eligible outside entry`() = runTest {
        assertEquals(ListenableWorker.Result.success(), worker(Data.EMPTY, selected = false).doWork())
        assertEquals(listOf(1L, 2L, 999L), queued)
        queued.clear()
        assertEquals(ListenableWorker.Result.success(), worker(workDataOf("manga_ids" to longArrayOf(2, 1))).doWork())
        assertEquals(listOf(1L, 2L), queued)
        queued.clear()
        assertEquals(ListenableWorker.Result.success(), worker(workDataOf("manga_ids" to longArrayOf())).doWork())
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `missing corrupt or conflicting selection fails before touching library or timestamp`() = runTest {
        val input = spill()
        val file = File(requireNotNull(input.getString("ids_file")))
        file.writeText(file.readText().dropLast(1))
        assertEquals(ListenableWorker.Result.failure(), worker(input).doWork())
        assertTrue(file.delete())
        assertEquals(ListenableWorker.Result.failure(), worker(input).doWork())
        val conflict = Data.Builder().putAll(input).putLongArray("manga_ids", longArrayOf(1)).build()
        assertEquals(ListenableWorker.Result.failure(), worker(conflict).doWork())
        assertEquals(ListenableWorker.Result.failure(), worker(Data.EMPTY).doWork())
        assertEquals(0L, preferences.lastUpdatedTimestamp.get())
        coVerify(exactly = 0) { graph.getLibraryManga.awaitForUpdate() }
        val notifier = graph.libraryUpdateNotifier
        coVerify(exactly = 4) { notifier.showSelectionErrorNotification() }
        verify(exactly = 0) { notifier.showUpdateNotifications(any()) }
        verify(exactly = 0) { graph.libraryUpdateStatus.start() }
    }

    @Test
    fun `source retry and cancellation preserve spill for a fresh worker with the same ID`() = runTest {
        val input = spill()
        sourcesReady.value = false
        assertEquals(ListenableWorker.Result.retry(), worker(input).doWork())
        assertEquals(0L, preferences.lastUpdatedTimestamp.get())
        sourcesReady.value = true
        coEvery { graph.getManga.isFavorite(any()) } throws CancellationException()
        assertThrows<CancellationException> { worker(input).doWork() }
        queued.clear()
        coEvery { graph.getManga.isFavorite(capture(queued)) } returns false
        repeat(2) {
            assertEquals(ListenableWorker.Result.success(), worker(input).doWork())
            assertEquals(listOf(1L, 2L), queued)
            queued.clear()
        }
    }

    private fun worker(input: Data, selected: Boolean = true): LibraryUpdateJob {
        val params = mockk<WorkerParameters>(relaxed = true) {
            every { id } returns workId
            every { inputData } returns input
            every { tags } returns if (selected) setOf("LibraryUpdate-selected") else emptySet()
        }
        return LibraryUpdateJob(context, params)
    }

    private fun spill(): Data = Data.Builder().apply {
        LibraryUpdateSelection.write(this, cacheDir, workId, ids)
    }.build()

    private fun entry(id: Long) = LibraryMangaForUpdate(
        id = id,
        source = 1,
        url = "novel-$id",
        title = "Novel $id",
        status = 0,
        favoriteAt = Instant.fromEpochMilliseconds(1),
        lastUpdate = null,
        nextUpdate = null,
        updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
        totalChapters = 0,
        readCount = 0,
        categories = emptyList(),
        isNovel = true,
    )
}
