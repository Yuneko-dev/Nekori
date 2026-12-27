package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkContinuation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.common.util.concurrent.Futures
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.sync.SyncDataJob
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LibraryUpdateJobStartNowTest {
    @TempDir
    lateinit var cacheDir: File

    private lateinit var context: Context
    private lateinit var workManager: WorkManager
    private lateinit var graph: AppGraph
    private val requests = mutableListOf<OneTimeWorkRequest>()

    @BeforeEach
    fun setUp() {
        graph = mockk(relaxed = true)
        context = mockk(moreInterfaces = arrayOf(GraphProvider::class)) {
            every { applicationContext } returns this@mockk
            every { cacheDir } returns this@LibraryUpdateJobStartNowTest.cacheDir
            every { (this@mockk as GraphProvider<*>).graph } returns graph
        }
        workManager = mockk(relaxed = true)

        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(context) } returns workManager
        setSyncEnabled(false)
        setWorkInfos()
        val info = workInfo(WorkInfo.State.ENQUEUED)
        every { workManager.getWorkInfoById(any()) } returns Futures.immediateFuture(info)
        every { workManager.getWorkInfoByIdFlow(any()) } returns flowOf(info)
        val operation = mockk<Operation> { every { result } returns Futures.immediateFuture(Operation.SUCCESS) }
        every { workManager.enqueueUniqueWork(any(), any(), capture(requests)) } returns operation
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(WorkManager.Companion)
    }

    @Test
    fun `generated request distinguishes absent true and false novel restriction`() {
        assertTrue(LibraryUpdateJob.startNow(context))
        assertTrue(LibraryUpdateJob.startNow(context, restrictToNovel = true))
        assertTrue(LibraryUpdateJob.startNow(context, restrictToNovel = false))

        assertEquals(3, requests.size)
        val restrictionKey = "restrict_to_novel"
        val booleanType = Boolean::class.javaObjectType
        assertFalse(requests[0].workSpec.input.hasKeyWithValueOfType(restrictionKey, booleanType))
        assertTrue(requests[1].workSpec.input.hasKeyWithValueOfType(restrictionKey, booleanType))
        assertTrue(requests[1].workSpec.input.getBoolean(restrictionKey, false))
        assertTrue(requests[2].workSpec.input.hasKeyWithValueOfType(restrictionKey, booleanType))
        assertFalse(requests[2].workSpec.input.getBoolean(restrictionKey, true))
    }

    @Test
    fun `unfinished manual unique work prevents another request`() {
        setWorkInfos(manualUniqueWork = listOf(workInfo(WorkInfo.State.ENQUEUED)))
        assertFalse(LibraryUpdateJob.startNow(context))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `running library update tag prevents another request`() {
        setWorkInfos(taggedWork = listOf(workInfo(WorkInfo.State.RUNNING)))
        assertFalse(LibraryUpdateJob.startNow(context))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `sync enabled chains sync before library update and retains restriction input`() {
        setSyncEnabled(true)
        val syncRequest = slot<OneTimeWorkRequest>()
        val libraryRequest = slot<OneTimeWorkRequest>()
        val continuation = mockk<WorkContinuation>(relaxed = true)
        every {
            workManager.beginUniqueWork(
                "LibraryUpdate-manual",
                ExistingWorkPolicy.KEEP,
                capture(syncRequest),
            )
        } returns continuation
        every { continuation.then(capture(libraryRequest)) } returns continuation

        assertTrue(LibraryUpdateJob.startNow(context, restrictToNovel = false))

        assertEquals(SyncDataJob::class.java.name, syncRequest.captured.workSpec.workerClassName)
        assertTrue(syncRequest.captured.tags.contains(SyncDataJob.TAG_MANUAL))
        assertEquals(LibraryUpdateJob::class.java.name, libraryRequest.captured.workSpec.workerClassName)
        assertTrue(libraryRequest.captured.tags.contains("LibraryUpdate"))
        assertTrue(libraryRequest.captured.tags.contains("LibraryUpdate-manual"))
        assertTrue(
            libraryRequest.captured.workSpec.input.hasKeyWithValueOfType(
                "restrict_to_novel",
                Boolean::class.javaObjectType,
            ),
        )
        assertFalse(libraryRequest.captured.workSpec.input.getBoolean("restrict_to_novel", true))
        verify(exactly = 1) { continuation.enqueue() }
    }

    @Test
    fun `500 selected IDs travel inline without a recovery file`() {
        val ids = LongArray(500) { Long.MAX_VALUE - it }

        assertTrue(LibraryUpdateJob.startNow(context, mangaIds = ids))

        val input = requests.single().workSpec.input
        assertEquals(ids.toList(), input.getLongArray("manga_ids")?.toList())
        assertFalse(input.keyValueMap.containsKey("ids_file"))
    }

    @Test
    fun `501 selected IDs travel through the cache file in selection order`() {
        val ids = LongArray(501) { Long.MAX_VALUE - it }

        assertTrue(LibraryUpdateJob.startNow(context, mangaIds = ids))

        val input = requests.single().workSpec.input
        assertFalse(input.keyValueMap.containsKey("manga_ids"))
        val file = File(requireNotNull(input.getString("ids_file")))
        assertEquals(cacheDir.canonicalFile, file.canonicalFile.parentFile)
        assertEquals(ids.toList(), file.readText().split(',').map(String::toLong))
        val selection = LibraryUpdateSelection.read(input, cacheDir, requests.single().id)
        assertEquals(ids.toList(), (selection as LibraryUpdateSelection.Selected).ids.toList())
        assertTrue("LibraryUpdate-selected" in requests.single().tags)
    }

    @Test
    fun `running sync prevents creating a selection file`() {
        setSyncEnabled(true)
        val sync = Futures.immediateFuture(listOf(workInfo(WorkInfo.State.RUNNING)))
        every { workManager.getWorkInfosByTag("SyncDataJob") } returns sync

        assertFalse(LibraryUpdateJob.startNow(context, mangaIds = LongArray(501)))
        verify(exactly = 0) { context.cacheDir }
    }

    @Test
    fun `KEEP losing a race removes only the rejected selection file`() {
        val ids = LongArray(501) { it.toLong() }
        assertTrue(LibraryUpdateJob.startNow(context, mangaIds = ids))
        every { workManager.getWorkInfoById(any()) } returns Futures.immediateFuture(null)
        assertFalse(LibraryUpdateJob.startNow(context, mangaIds = ids))

        assertTrue(requests.first().id != requests.last().id)
        assertTrue(File(requireNotNull(requests.first().workSpec.input.getString("ids_file"))).isFile)
        assertFalse(File(requireNotNull(requests.last().workSpec.input.getString("ids_file"))).exists())
    }

    private fun setSyncEnabled(enabled: Boolean) {
        val syncPreferences = mockk<SyncPreferences> {
            every { isSyncEnabled() } returns enabled
        }
        every { graph.syncPreferences } returns syncPreferences
    }

    private fun setWorkInfos(
        taggedWork: List<WorkInfo> = emptyList(),
        manualUniqueWork: List<WorkInfo> = emptyList(),
    ) {
        every { workManager.getWorkInfosByTag(any()) } returns Futures.immediateFuture(taggedWork)
        every { workManager.getWorkInfosForUniqueWork(any()) } returns Futures.immediateFuture(manualUniqueWork)
    }

    private fun workInfo(state: WorkInfo.State): WorkInfo = mockk {
        every { this@mockk.state } returns state
    }
}
