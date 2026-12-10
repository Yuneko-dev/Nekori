package eu.kanade.tachiyomi.network.interceptor

import eu.kanade.tachiyomi.network.interceptor.CloudflareVerifier.Result
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class CloudflareVerificationGateTest {

    private var now = 1_000_000L
    private val gate = CloudflareVerificationGate(declineCooldownMs = 30_000L, clock = { now })

    @Test
    fun `a pass lets the request go again`() {
        assertTrue(gate.verify("a.example", alreadyPassed = { false }) { Result.PASSED })
    }

    @Test
    fun `after a decline the host is not asked again within the cooldown`() {
        val asks = AtomicInteger()
        assertFalse(
            gate.verify("a.example", { false }) {
                asks.incrementAndGet()
                Result.DECLINED
            },
        )
        now += 29_999L
        assertFalse(
            gate.verify("a.example", { false }) {
                asks.incrementAndGet()
                Result.PASSED
            },
        )
        assertEquals(1, asks.get())
        now += 1L
        assertTrue(
            gate.verify("a.example", { false }) {
                asks.incrementAndGet()
                Result.PASSED
            },
        )
        assertEquals(2, asks.get())
    }

    @Test
    fun `a check that could not be shown does not start the cooldown`() {
        assertFalse(gate.verify("a.example", { false }) { Result.NOT_SHOWN })
        assertTrue(gate.verify("a.example", { false }) { Result.PASSED })
    }

    @Test
    fun `a decline on one host does not stop another`() {
        gate.verify("a.example", { false }) { Result.DECLINED }
        assertTrue(gate.verify("b.example", { false }) { Result.PASSED })
    }

    @Test
    fun `a request waiting on the same host reuses the pass instead of asking`() {
        val cleared = AtomicBoolean(false)
        val asks = AtomicInteger()
        val firstAsking = CountDownLatch(1)
        val release = CountDownLatch(1)
        var first = false
        val t = thread {
            first = gate.verify("a.example", { cleared.get() }) {
                asks.incrementAndGet()
                firstAsking.countDown()
                release.await(5, TimeUnit.SECONDS)
                cleared.set(true)
                Result.PASSED
            }
        }
        assertTrue(firstAsking.await(5, TimeUnit.SECONDS))
        val second = AtomicReference<Boolean?>(null)
        val t2 = thread {
            second.set(
                gate.verify("a.example", { cleared.get() }) {
                    asks.incrementAndGet()
                    Result.DECLINED
                },
            )
        }
        Thread.sleep(100)
        assertNull(second.get()) // still waiting for the first check
        release.countDown()
        t.join(5_000)
        t2.join(5_000)
        assertTrue(first)
        assertEquals(true, second.get())
        assertEquals(1, asks.get())
    }

    @Test
    fun `clearance is read from a cookie header`() {
        assertEquals("abc.def-1", cfClearanceIn("a=1; cf_clearance=abc.def-1; b=2"))
        assertEquals("x", cfClearanceIn("cf_clearance=x"))
        assertNull(cfClearanceIn("a=1; xcf_clearance=nope"))
        assertNull(cfClearanceIn("cf_clearance="))
        assertNull(cfClearanceIn(null))
    }

    @Test
    fun `only a different clearance counts as new`() {
        assertTrue(isNewClearance("new", "old"))
        assertTrue(isNewClearance("new", null))
        assertFalse(isNewClearance("old", "old"))
        assertFalse(isNewClearance(null, "old"))
    }
}
