@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.ui.reader.setting.RegexReplacement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Isolated real containment; never occupies or quarantines the production singleton. */
internal class ReplacementContainmentTestFixture(quarantined: Boolean = false) : AutoCloseable {
    val rule = RegexReplacement("private title", "foo", "bar", isRegex = false)
    private val timeout = RegexTimeout<RegexReplacementsProcessor.MatcherKey>(
        workerCount = 1,
        timeoutMs = if (quarantined) 100 else 10_000,
    )
    val processor = RegexReplacementsProcessor.Processor(timeout)
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val failure = AtomicReference<Throwable?>()
    private val caller = thread(name = "replacement-test-holder") {
        try {
            val key = if (quarantined) {
                RegexReplacementsProcessor.MatcherKey(rule)
            } else {
                RegexReplacementsProcessor.MatcherKey("occupied", false, false, false)
            }
            timeout.run(key) {
                entered.countDown()
                while (true) {
                    try {
                        if (release.await(10, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // Model native work that outlives the caller's wait, then release it in cleanup.
                    }
                }
            }
        } catch (error: Throwable) {
            failure.set(error)
        }
    }

    init {
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS), "Containment worker did not start")
            if (quarantined) {
                caller.join(2_000)
                assertFalse(caller.isAlive)
                assertTrue(failure.get() is RegexTimeoutException)
                // Prove quarantine also survives late completion with the slot no longer occupied.
                finishWork()
                assertEquals(1, timeout.snapshot().quarantined)
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun finishWork() {
        release.countDown()
        caller.join(2_000)
        assertFalse(caller.isAlive)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (timeout.snapshot().outstanding != 0 && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(0, timeout.snapshot().outstanding)
    }

    override fun close() {
        release.countDown()
        caller.join(2_000)
        timeout.close()
        assertTrue(timeout.awaitTermination(2_000), "Containment worker did not terminate after release")
        assertFalse(caller.isAlive)
        val error = failure.get()
        assertTrue(error == null || error is RegexTimeoutException, "Unexpected holder failure: ${error?.javaClass}")
    }
}
