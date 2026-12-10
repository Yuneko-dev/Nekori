package eu.kanade.tachiyomi.data.library

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkContinuation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.common.util.concurrent.ListenableFuture
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.sync.SyncDataJob
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.registry.default.DefaultRegistrar
import java.io.File

class LibraryUpdateJobStartNowTest {
    private lateinit var previousInjekt: InjektScope
    private lateinit var context: Context
    private lateinit var workManager: WorkManager

    @BeforeEach
    fun setUp() {
        previousInjekt = Injekt
        context = mockk()
        workManager = mockk(relaxed = true)

        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(context) } returns workManager
        setSyncEnabled(false)
        setWorkInfos()
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(WorkManager.Companion)
        Injekt = previousInjekt
    }

    @Test
    fun `generated request distinguishes absent true and false novel restriction`() {
        val requests = captureManualRequests()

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
        val requests = captureManualRequests()

        assertFalse(LibraryUpdateJob.startNow(context))

        assertTrue(requests.isEmpty())
        verify(exactly = 0) {
            workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>())
        }
    }

    @Test
    fun `running library update tag prevents another request`() {
        setWorkInfos(taggedWork = listOf(workInfo(WorkInfo.State.RUNNING)))
        val requests = captureManualRequests()

        assertFalse(LibraryUpdateJob.startNow(context))

        assertTrue(requests.isEmpty())
        verify(exactly = 0) {
            workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>())
        }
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
        val requests = captureManualRequests()
        val ids = LongArray(500) { Long.MAX_VALUE - it }

        assertTrue(LibraryUpdateJob.startNow(context, mangaIds = ids))

        val input = requests.single().workSpec.input
        assertEquals(ids.toList(), input.getLongArray("manga_ids")?.toList())
        assertFalse(input.keyValueMap.containsKey("ids_file"))
    }

    @Test
    fun `501 selected IDs travel through the cache file in selection order`(@TempDir cacheDir: File) {
        every { context.cacheDir } returns cacheDir
        val requests = captureManualRequests()
        val ids = LongArray(501) { Long.MAX_VALUE - it }

        assertTrue(LibraryUpdateJob.startNow(context, mangaIds = ids))

        val input = requests.single().workSpec.input
        assertFalse(input.keyValueMap.containsKey("manga_ids"))
        val file = File(requireNotNull(input.getString("ids_file")))
        assertEquals(cacheDir.canonicalFile, file.canonicalFile.parentFile)
        assertEquals(ids.toList(), file.readText().split(',').map(String::toLong))
    }

    private fun captureManualRequests(): MutableList<OneTimeWorkRequest> {
        val requests = mutableListOf<OneTimeWorkRequest>()
        every {
            workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>())
        } answers {
            requests += thirdArg<OneTimeWorkRequest>()
            mockk(relaxed = true)
        }
        return requests
    }

    private fun setSyncEnabled(enabled: Boolean) {
        val syncPreferences = mockk<SyncPreferences> {
            every { isSyncEnabled() } returns enabled
        }
        Injekt = InjektScope(DefaultRegistrar()).also {
            it.addSingleton<SyncPreferences>(syncPreferences)
        }
    }

    private fun setWorkInfos(
        taggedWork: List<WorkInfo> = emptyList(),
        manualUniqueWork: List<WorkInfo> = emptyList(),
    ) {
        every { workManager.getWorkInfosByTag(any()) } returns workInfosFuture(taggedWork)
        every { workManager.getWorkInfosForUniqueWork(any()) } returns workInfosFuture(manualUniqueWork)
    }

    private fun workInfosFuture(workInfos: List<WorkInfo>): ListenableFuture<List<WorkInfo>> =
        mockk<ListenableFuture<List<WorkInfo>>> {
            every { get() } returns workInfos
        }

    private fun workInfo(state: WorkInfo.State): WorkInfo = mockk {
        every { this@mockk.state } returns state
    }
}
