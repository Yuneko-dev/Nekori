package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class RegexTimeoutTest {
    @Test
    fun `fast consecutive calls do not lose worker handoff races`() {
        RegexTimeout<String>(workerCount = 1).use { timeout ->
            repeat(1_000) { assertEquals(it, timeout.run("quick") { it }) }
        }
    }

    @Test
    fun `timed out non cooperative work keeps its bounded slot until it exits`() {
        val timeout = RegexTimeout<String>(workerCount = 1, timeoutMs = 50)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        try {
            val caller = thread(start = true) {
                try {
                    assertThrows(RegexTimeoutException::class.java) {
                        timeout.run("slow") {
                            entered.countDown()
                            awaitIgnoringInterrupt(release)
                            finished.countDown()
                            "late"
                        }
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            caller.join(2_000)
            assertFalse(caller.isAlive)
            assertEquals(null, failure.get())
            assertEquals(1, timeout.snapshot().running)
            assertEquals(1, timeout.snapshot().quarantined)
            assertThrows(RegexQuarantinedException::class.java) {
                timeout.run("slow") { "must not restart" }
            }
            assertThrows(RegexCapacityException::class.java) {
                timeout.run("another") { "must not start" }
            }

            release.countDown()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertTrue(await { timeout.snapshot().outstanding == 0 })
            assertEquals(0, timeout.snapshot().running)
        } finally {
            release.countDown()
            timeout.close()
        }
    }

    @Test
    fun `saturated executor has no queue and rejects instead of waiting`() {
        val timeout = RegexTimeout<String>(workerCount = 1, timeoutMs = 50)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val first = thread(start = true) {
                runCatching {
                    timeout.run("first") {
                        entered.countDown()
                        awaitIgnoringInterrupt(release)
                        "first"
                    }
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            first.join(2_000)
            assertFalse(first.isAlive)
            assertThrows(RegexCapacityException::class.java) {
                timeout.run("queued") { "must not start" }
            }
            assertEquals(1, timeout.snapshot().running)
            assertEquals(0, timeout.snapshot().queued)
            assertEquals(1, timeout.snapshot().quarantined)
            release.countDown()
        } finally {
            release.countDown()
            timeout.close()
        }
    }

    @Test
    fun `interrupting the waiter blocks reentry until the abandoned worker exits`() {
        val timeout = RegexTimeout<String>(workerCount = 1, timeoutMs = 2_000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        try {
            val caller = thread(start = true) {
                try {
                    timeout.run("canceled") {
                        entered.countDown()
                        awaitIgnoringInterrupt(release)
                        "late"
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    canceled.countDown()
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            assertTrue(canceled.await(2, TimeUnit.SECONDS))
            assertEquals(1, timeout.snapshot().running)
            assertEquals(0, timeout.snapshot().quarantined)
            assertThrows(RegexQuarantinedException::class.java) {
                timeout.run("canceled") { "must not overlap abandoned work" }
            }
            release.countDown()
            caller.join(2_000)
            assertFalse(caller.isAlive)
            assertTrue(await { timeout.snapshot().outstanding == 0 })
            assertEquals("reused after worker exit", timeout.run("canceled") { "reused after worker exit" })
        } finally {
            release.countDown()
            timeout.close()
        }
    }

    @Test
    fun `full quarantine history rejects new matchers instead of evicting old ones`() {
        val timeout = RegexTimeout<String>(workerCount = 1, timeoutMs = 50, quarantineLimit = 1)
        val release = CountDownLatch(1)
        try {
            assertThrows(RegexTimeoutException::class.java) {
                timeout.run("slow") { awaitIgnoringInterrupt(release) }
            }
            release.countDown()
            assertTrue(await { timeout.snapshot().outstanding == 0 })
            assertThrows(RegexQuarantinedException::class.java) { timeout.run("slow") { "not rerun" } }
            assertThrows(RegexCapacityException::class.java) { timeout.run("new") { "not admitted" } }
            assertEquals(1, timeout.snapshot().quarantined)
        } finally {
            release.countDown()
            timeout.close()
        }
    }

    private fun await(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(1)
        }
        return condition()
    }

    private fun awaitIgnoringInterrupt(latch: CountDownLatch) {
        while (true) {
            try {
                if (latch.await(10, TimeUnit.MILLISECONDS)) return
            } catch (_: InterruptedException) {
                // Model a native matcher that does not cooperate with Thread.interrupt().
            }
        }
    }
}
