package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun `first false consumer waits through an already pending successor`() = runTest {
        val release = CompletableDeferred<Unit>()
        val running = MutableStateFlow(false)
        val signals = mutableListOf<Boolean>()
        var pending = true
        var runs = 0
        val runner = TranslationQueueRunner(this, { pending }, {
            signals += it
            running.value = it
        }) {
            runs++
            pending = runs == 1
            if (runs == 2) release.await()
        }

        runner.start()
        val completion = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            running.first { !it }
        }
        try {
            runCurrent()
            runs shouldBe 2
            signals.none { !it } shouldBe true
            completion.isCompleted shouldBe false
            runner.isRunning() shouldBe true

            release.complete(Unit)
            runCurrent()
            completion.await() shouldBe false
            runner.isRunning() shouldBe false
        } finally {
            release.complete(Unit)
            runner.stop()
        }
    }

    @Test
    fun `handoff reports completion when the successor admission no longer finds work`() = runTest {
        val signals = mutableListOf<Boolean>()
        var checks = 0
        var runs = 0
        val runner = TranslationQueueRunner(this, { ++checks < 3 }, { signals += it }) { runs++ }
        runner.start()
        advanceUntilIdle()

        runs shouldBe 1
        signals.last() shouldBe false
        runner.isRunning() shouldBe false
    }

    @Test
    fun `enqueue admission cannot publish work inside a retiring owners final empty observation`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pending = AtomicBoolean(true)
        val checks = AtomicInteger()
        val runs = AtomicInteger()
        val finalEmptyObserved = CountDownLatch(1)
        val releaseRetirement = CountDownLatch(1)
        val releaseSuccessor = CompletableDeferred<Unit>()
        val terminalWithWork = CopyOnWriteArrayList<Boolean>()
        val runner = TranslationQueueRunner(scope, {
            val observed = pending.get()
            if (checks.incrementAndGet() == 2) {
                finalEmptyObserved.countDown()
                check(releaseRetirement.await(10, TimeUnit.SECONDS))
            }
            observed
        }, { running -> if (!running) terminalWithWork += pending.get() }) {
            pending.set(false)
            if (runs.incrementAndGet() > 1) releaseSuccessor.await()
        }
        val producerAttempted = CountDownLatch(1)
        val accepted = AtomicBoolean()
        val producer = Thread {
            producerAttempted.countDown()
            accepted.set(
                runner.enqueue {
                    pending.set(true)
                    true
                },
            )
        }
        try {
            runner.start()
            assertTrue(finalEmptyObserved.await(10, TimeUnit.SECONDS))
            producer.start()
            assertTrue(producerAttempted.await(10, TimeUnit.SECONDS))
            // The producer is provably waiting for the runner's monitor, not merely unscheduled.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (producer.state != Thread.State.BLOCKED) {
                check(producer.isAlive && System.nanoTime() < deadline)
                Thread.yield()
            }
            releaseRetirement.countDown()
            producer.join(10_000)
            assertTrue(!producer.isAlive)
            assertTrue(accepted.get())
            runner.isRunning() shouldBe true
            assertTrue(terminalWithWork.none { it }, "A terminal false was published after accepting new work")
        } finally {
            releaseRetirement.countDown()
            releaseSuccessor.complete(Unit)
            producer.join(10_000)
            runner.stop()
            scope.cancel()
        }
    }
}
