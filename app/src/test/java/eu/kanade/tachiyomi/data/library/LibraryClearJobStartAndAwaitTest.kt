package eu.kanade.tachiyomi.data.library

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import io.mockk.Called
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.interactor.RemoveChapters
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.repository.MangaRepository
import java.io.File
import java.io.IOException
import java.util.UUID

class LibraryClearJobStartAndAwaitTest {
    @TempDir
    lateinit var cacheDir: File

    private val context = mockk<Context>()
    private val workManager = mockk<WorkManager>()
    private val operation = mockk<Operation>()
    private val requests = Channel<OneTimeWorkRequest>(Channel.UNLIMITED)
    private val operations = listOf(LibraryClearJob.OP_CLEAR_COVERS, LibraryClearJob.OP_CLEAR_CHAPTERS)

    @BeforeEach
    fun setUp() {
        mockkObject(WorkManager.Companion)
        every { WorkManager.getInstance(context) } returns workManager
        every { context.cacheDir } returns cacheDir
        every {
            workManager.enqueueUniqueWork(
                "LibraryClearJob",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                any<OneTimeWorkRequest>(),
            )
        } answers {
            requests.trySend(thirdArg()).getOrThrow()
            operation
        }
    }

    @AfterEach
    fun tearDown() {
        requests.close()
        unmockkObject(WorkManager.Companion)
    }

    @Test
    fun `async start enqueues without reading or blocking on the Operation result`() {
        every { operation.result } throws AssertionError("Async start must not wait for enqueue completion")
        val ids = listOf(1L, Long.MAX_VALUE, 3L)

        LibraryClearJob.start(context, ids, operations)

        val request = requests.tryReceive().getOrThrow()
        assertEquals(LibraryClearJob::class.java.name, request.workSpec.workerClassName)
        assertTrue("LibraryClearJob" in request.tags)
        assertArrayEquals(ids.toLongArray(), request.workSpec.input.getLongArray("manga_ids"))
        assertEquals(operations.joinToString(","), request.workSpec.input.getString("operations"))
        assertNull(request.workSpec.input.getString("ids_file"))
        verify(exactly = 0) { operation.result }
        verify(exactly = 0) { workManager.getWorkInfoByIdFlow(any()) }
        verify(exactly = 0) { context.cacheDir }
    }

    @Test
    fun `no IDs or no operations returns success before Context or WorkManager access`() = runTest {
        val unusedContext = mockk<Context>()
        val inputs = listOf(
            emptyList<Long>() to operations,
            listOf(1L) to emptyList<String>(),
            emptyList<Long>() to emptyList<String>(),
        )

        inputs.forEach { (ids, selectedOperations) ->
            LibraryClearJob.start(unusedContext, ids, selectedOperations)
            assertTrue(LibraryClearJob.startAndAwait(unusedContext, ids, selectedOperations))
        }

        verify { unusedContext wasNot Called }
        verify { workManager wasNot Called }
        verify(exactly = 0) { WorkManager.getInstance(any()) }
    }

    @Test
    fun `large starts retain separate UUID owned input snapshots without a clock dependency`() {
        val firstIds = (1L..501L).toList()
        val secondIds = (1_001L..1_501L).toList()

        LibraryClearJob.start(context, firstIds, operations)
        LibraryClearJob.start(context, secondIds, operations)

        val first = requests.tryReceive().getOrThrow()
        val second = requests.tryReceive().getOrThrow()
        val firstFile = stagedIds(first)
        val secondFile = stagedIds(second)
        assertNotEquals(first.id, second.id)
        assertNotEquals(firstFile, secondFile)
        assertEquals(firstIds.joinToString(","), firstFile.readText())
        assertEquals(secondIds.joinToString(","), secondFile.readText())
        listOf(first to firstFile, second to secondFile).forEach { (request, file) ->
            assertEquals(cacheDir.absoluteFile, file.parentFile)
            val owner = file.name.removePrefix("clear_job_ids_").removeSuffix(".txt")
            assertEquals(owner, UUID.fromString(owner).toString())
            assertNull(request.workSpec.input.getLongArray("manga_ids"))
        }
    }

    @Test
    fun `checked start awaits enqueue success before observing the exact request terminal state`() = runTest {
        val enqueued = SettableFuture.create<Operation.State.SUCCESS>()
        every { operation.result } returns enqueued
        val observedId = CompletableDeferred<UUID>()
        val states = MutableStateFlow<WorkInfo?>(null)
        every { workManager.getWorkInfoByIdFlow(any()) } answers {
            observedId.complete(firstArg())
            states
        }
        val result = async { LibraryClearJob.startAndAwait(context, listOf(17L), operations) }
        val request = requests.receive()

        assertFalse(result.isCompleted)
        verify(exactly = 0) { workManager.getWorkInfoByIdFlow(any()) }
        enqueued.set(Operation.SUCCESS)
        assertEquals(request.id, observedId.await())
        states.value = workInfo(WorkInfo.State.RUNNING)
        assertFalse(result.isCompleted)
        states.value = workInfo(WorkInfo.State.SUCCEEDED)

        assertTrue(result.await())
        verify(exactly = 1) { workManager.getWorkInfoByIdFlow(request.id) }
    }

    @ParameterizedTest
    @EnumSource(WorkInfo.State::class, names = ["FAILED", "CANCELLED"])
    fun `an accepted enqueue with a failed or cancelled worker is not successful cleanup`(
        terminal: WorkInfo.State,
    ) = runTest {
        every { operation.result } returns Futures.immediateFuture(Operation.SUCCESS)
        every { workManager.getWorkInfoByIdFlow(any()) } returns flowOf(
            null,
            workInfo(WorkInfo.State.ENQUEUED),
            workInfo(WorkInfo.State.RUNNING),
            workInfo(terminal),
        )

        assertFalse(LibraryClearJob.startAndAwait(context, listOf(17L), operations))

        val request = requests.receive()
        verify(exactly = 1) { workManager.getWorkInfoByIdFlow(request.id) }
    }

    @Test
    fun `synchronous enqueue refusal removes only its staged input and never observes worker state`() = runTest {
        val unrelated = File(cacheDir, "unrelated-input.txt").apply { writeText("keep") }
        val failure = IOException("enqueue refused")
        every {
            workManager.enqueueUniqueWork(any(), any(), any<OneTimeWorkRequest>())
        } throws failure

        val thrown = assertThrows<IOException> {
            LibraryClearJob.startAndAwait(context, (1L..501L).toList(), operations)
        }

        assertEquals(failure.message, thrown.message)
        assertEquals(listOf(unrelated), cacheDir.listFiles()!!.toList())
        verify(exactly = 0) { workManager.getWorkInfoByIdFlow(any()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed post handoff Operation preserves the complete staged input and propagates its cause`(
        schedulingFailure: Boolean,
    ) = runTest {
        val ids = (1L..500L).toList() + Long.MAX_VALUE
        val unrelated = File(cacheDir, "unrelated-input.txt").apply { writeText("keep") }
        val failure = if (schedulingFailure) {
            IllegalStateException("scheduling failed after WorkSpec commit")
        } else {
            IOException("asynchronous enqueue failed")
        }
        every { operation.result } returns Futures.immediateFailedFuture(failure)

        val thrown = assertThrows<Exception> {
            LibraryClearJob.startAndAwait(context, ids, operations)
        }

        assertEquals(failure.javaClass, thrown.javaClass)
        assertEquals(failure.message, thrown.message)
        val inputFile = stagedIds(requests.receive())
        assertTrue(inputFile.isFile, "A failed Operation does not prove its WorkSpec was not persisted")
        assertEquals(ids.joinToString(","), inputFile.readText())
        assertEquals("keep", unrelated.readText())
        verify(exactly = 0) { workManager.getWorkInfoByIdFlow(any()) }
    }

    @Test
    fun `a captured large request remains consumable by the real worker after its Operation fails`() = runTest {
        val ids = (1L..500L).toList() + Long.MAX_VALUE
        val enqueueResult = SettableFuture.create<Operation.State.SUCCESS>()
        val resultRequested = CompletableDeferred<Unit>()
        every { operation.result } answers {
            resultRequested.complete(Unit)
            enqueueResult
        }
        val schedulingFailure = IllegalStateException("scheduling failed after WorkSpec commit")
        val caller = async {
            assertThrows<IllegalStateException> {
                LibraryClearJob.startAndAwait(context, ids, listOf(LibraryClearJob.OP_CLEAR_CHAPTERS))
            }
        }
        val request = requests.receive()
        resultRequested.await()
        val inputFile = stagedIds(request)
        assertEquals(ids.joinToString(","), inputFile.readText())

        // Model the failed scheduling result of an already handed-off request, not DB rollback.
        enqueueResult.setException(schedulingFailure)
        val thrown = caller.await()
        assertEquals(schedulingFailure.javaClass, thrown.javaClass)
        assertEquals(schedulingFailure.message, thrown.message)
        verify(exactly = 0) { workManager.getWorkInfoByIdFlow(any()) }

        val consumedChunks = mutableListOf<List<Long>>()
        val workerResult = consumeWithRealWorker(request, consumedChunks)

        assertEquals(ListenableWorker.Result.success(), workerResult)
        assertEquals(ids.chunked(200), consumedChunks)
        assertFalse(inputFile.exists(), "The worker, not the failed enqueue waiter, consumes its staged input")
    }

    @Test
    fun `cancelling the enqueue wait does not remove input which a queued worker may still own`() = runTest {
        val ids = (1L..501L).toList()
        val enqueueResult = SettableFuture.create<Operation.State.SUCCESS>()
        val resultRequested = CompletableDeferred<Unit>()
        every { operation.result } answers {
            resultRequested.complete(Unit)
            enqueueResult
        }
        val result = async { LibraryClearJob.startAndAwait(context, ids, operations) }
        val request = requests.receive()
        resultRequested.await()

        result.cancelAndJoin()

        assertTrue(result.isCancelled)
        assertTrue(stagedIds(request).exists())
        assertEquals(ids.joinToString(","), stagedIds(request).readText())
        verify(exactly = 0) { workManager.getWorkInfoByIdFlow(any()) }
    }

    private suspend fun consumeWithRealWorker(
        request: OneTimeWorkRequest,
        consumedChunks: MutableList<List<Long>>,
    ): ListenableWorker.Result {
        val removeChapters = mockk<RemoveChapters>()
        val library = mockk<GetLibraryManga>()
        val graph = mockk<AppGraph>(relaxed = true) {
            every { coverCache } returns mockk()
            every { this@mockk.removeChapters } returns removeChapters
            every { mangaRepository } returns mockk()
            every { getLibraryManga } returns library
        }
        val graphContext = mockk<Context>(moreInterfaces = arrayOf(GraphProvider::class)) {
            every { applicationContext } returns this@mockk
            every { (this@mockk as GraphProvider<*>).graph } returns graph
            every { cacheDir } returns context.cacheDir
        }
        val parameters = mockk<WorkerParameters>(relaxed = true) {
            every { inputData } returns request.workSpec.input
        }
        val presentationStatics = arrayOf(
            "eu.kanade.tachiyomi.util.system.WorkManagerExtensionsKt",
            "eu.kanade.tachiyomi.util.system.NotificationExtensionsKt",
            "tachiyomi.core.common.i18n.LocalizeKt",
        )
        try {
            // Match LibraryClearJobCleanupTest: keep real file loading, worker dispatch and chunks.
            mockkStatic(*presentationStatics)
            coEvery { any<CoroutineWorker>().setForegroundSafely() } just Runs
            every { graphContext.stringResource(any<StringResource>()) } returns "Cleanup"
            every { graphContext.stringResource(any<StringResource>(), *anyVararg()) } returns "Complete"
            every { graphContext.cancelNotification(any()) } just Runs
            every { graphContext.notify(any(), any<Notification>()) } just Runs
            every { library.notifyChanged() } just Runs
            val builder = mockk<NotificationCompat.Builder>()
            every { builder.setContentTitle(any()) } returns builder
            every { builder.setContentText(any()) } returns builder
            every { builder.setProgress(any(), any(), any()) } returns builder
            every { builder.build() } returns mockk()
            every { graphContext.notificationBuilder(any(), any()) } returns builder
            coEvery { removeChapters.awaitByMangaIds(any()) } coAnswers {
                consumedChunks += firstArg<List<Long>>().toList()
            }

            return LibraryClearJob(graphContext, parameters).doWork()
        } finally {
            unmockkStatic(*presentationStatics)
        }
    }

    private fun workInfo(state: WorkInfo.State): WorkInfo = mockk {
        every { this@mockk.state } returns state
    }

    private fun stagedIds(request: OneTimeWorkRequest): File =
        File(requireNotNull(request.workSpec.input.getString("ids_file")))
}
