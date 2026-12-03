package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test

class TranslationQueueRunnerTest {
    @Test
    fun `running is synchronous and repeated start does not create another owner`() = runTest {
        var pending = true
        var running = false
        var runs = 0
        val runner = TranslationQueueRunner(this, { pending }, { running = it }) {
            runs++
            pending = false
        }

        runner.start()
        running shouldBe true
        runner.start()
        advanceUntilIdle()
        runs shouldBe 1
        running shouldBe false
        runner.isRunning() shouldBe false
    }

    @Test
    fun `stop start stop start waits through every cancelled waiter and old checkpoint`() = runTest {
        val releaseCheckpoint = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        var pending = true
        var runs = 0
        var running = false
        val runner = TranslationQueueRunner(this, { pending }, { running = it }) {
            runs++
            if (runs == 1) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        releaseCheckpoint.await()
                        events += "old checkpoint"
                    }
                }
            } else {
                events += "new run"
                pending = false
            }
        }

        runner.start()
        runCurrent()
        runner.stop()
        runCurrent()
        runner.start()
        runCurrent()
        runner.stop()
        runner.start()
        runCurrent()
        runs shouldBe 1
        running shouldBe true
        events shouldBe emptyList()

        releaseCheckpoint.complete(Unit)
        advanceUntilIdle()
        events shouldBe listOf("old checkpoint", "new run")
        runs shouldBe 2
        running shouldBe false
    }

    @Test
    fun `work arriving between the empty check and owner cleanup is not stranded`() = runTest {
        var pending = true
        var runs = 0
        val runner = TranslationQueueRunner(this, { pending }, {}) {
            runs++
            pending = runs == 1
        }
        runner.start()
        advanceUntilIdle()
        runs shouldBe 2
    }
}
