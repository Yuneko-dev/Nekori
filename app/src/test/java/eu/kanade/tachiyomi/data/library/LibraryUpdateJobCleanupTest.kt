package eu.kanade.tachiyomi.data.library

import androidx.work.Data
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.common.util.concurrent.Futures
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutionException

class LibraryUpdateJobCleanupTest {
    @TempDir
    lateinit var cacheDir: File

    private val wm = mockk<WorkManager>()
    private val id = UUID.randomUUID()
    private val input = Data.Builder()
    private val failure = IllegalStateException("Scheduling failed")
    private val operation = mockk<Operation> {
        every { result } returns Futures.immediateFailedFuture(failure)
    }

    @Test
    fun `failed enqueue without committed work releases its own file`() {
        val spill = spill()
        every { wm.getWorkInfoById(id) } returns Futures.immediateFuture(null)
        assertThrows<ExecutionException> { LibraryUpdateSelection.enqueue(wm, id, spill) { operation } }
        assertFalse(spill.exists())
    }

    @Test
    fun `synchronous enqueue rejection releases its own file`() {
        val spill = spill()
        assertThrows<IllegalStateException> { LibraryUpdateSelection.enqueue(wm, id, spill) { throw failure } }
        assertFalse(spill.exists())
    }

    @Test
    fun `recovery cannot clean a different workers file`() {
        val spill = spill()
        LibraryUpdateSelection.resumeCleanup(wm, input.build(), cacheDir, UUID.randomUUID())
        verify(exactly = 0) { wm.getWorkInfoByIdFlow(any()) }
        assertTrue(spill.isFile)
    }

    @ParameterizedTest
    @EnumSource(WorkInfo.State::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
    fun `committed work retains selection across stop until terminal state`(terminal: WorkInfo.State) = runBlocking {
        val spill = spill()
        val blocked = info(WorkInfo.State.BLOCKED)
        val running = info(WorkInfo.State.RUNNING)
        val retry = info(WorkInfo.State.ENQUEUED)
        val finished = info(terminal)
        val stopped = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        every { wm.getWorkInfoById(id) } returns Futures.immediateFuture(blocked)
        every { wm.getWorkInfoByIdFlow(id) } returns flow {
            emit(blocked)
            emit(running)
            emit(retry)
            stopped.complete(Unit)
            finish.await()
            emit(finished)
        }

        // The operation failed after committing the WorkSpec, which can still run.
        assertTrue(LibraryUpdateSelection.enqueue(wm, id, spill) { operation })
        withTimeout(5_000) {
            stopped.await()
            assertTrue(spill.isFile)
            finish.complete(Unit)
            while (spill.exists()) delay(10)
        }
    }

    private fun spill() = requireNotNull(LibraryUpdateSelection.write(input, cacheDir, id, LongArray(501)))

    private fun info(state: WorkInfo.State) = mockk<WorkInfo> {
        every { this@mockk.state } returns state
    }
}
