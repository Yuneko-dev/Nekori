@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PluginMutationsTest {
    @Test
    fun `different target mutations progress independently`() = runTest {
        val mutations = PluginMutations()
        val release = CompletableDeferred<Unit>()
        val firstEntered = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = launch {
            mutations.withPlugin("alpha") {
                firstEntered.complete(Unit)
                release.await()
            }
        }
        firstEntered.await()
        val second = launch { mutations.withPlugin("beta") { secondEntered.complete(Unit) } }
        testScheduler.runCurrent()
        assertTrue(secondEntered.isCompleted)
        assertFalse(first.isCompleted)
        release.complete(Unit)
        first.join()
        second.join()
    }

    @Test
    fun `same target waits and a failed action releases ownership`() = runTest {
        val mutations = PluginMutations()
        val entered = CompletableDeferred<Unit>()
        var secondEntered = false
        val first = launch {
            mutations.withPlugin("alpha") {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        val second = launch { mutations.withPlugin("alpha") { secondEntered = true } }
        testScheduler.runCurrent()
        assertFalse(secondEntered)
        first.cancelAndJoin()
        second.join()
        assertTrue(secondEntered)

        assertThrows<IllegalStateException> {
            mutations.withPlugin("alpha") { error("rejected") }
        }
        mutations.withPlugin("alpha") { }
    }

    @Test
    fun `scan waits for a target then excludes targets and other scans`() = runTest {
        val mutations = PluginMutations()
        val targetEntered = CompletableDeferred<Unit>()
        val releaseTarget = CompletableDeferred<Unit>()
        val scanEntered = CompletableDeferred<Unit>()
        val releaseScan = CompletableDeferred<Unit>()
        var nextTargetEntered = false
        var nextScanEntered = false
        val target = launch {
            mutations.withPlugin("alpha") {
                targetEntered.complete(Unit)
                releaseTarget.await()
            }
        }
        targetEntered.await()
        val scan = launch {
            mutations.withScan {
                scanEntered.complete(Unit)
                releaseScan.await()
            }
        }
        testScheduler.runCurrent()
        assertFalse(scanEntered.isCompleted)
        releaseTarget.complete(Unit)
        scanEntered.await()
        val nextTarget = launch { mutations.withPlugin("beta") { nextTargetEntered = true } }
        val nextScan = launch { mutations.withScan { nextScanEntered = true } }
        testScheduler.runCurrent()
        assertFalse(nextTargetEntered)
        assertFalse(nextScanEntered)
        releaseScan.complete(Unit)
        target.join()
        scan.join()
        nextTarget.join()
        nextScan.join()
        assertTrue(nextTargetEntered)
        assertTrue(nextScanEntered)
    }

    @Test
    fun `cancelled target waiter cannot release the active owner`() = runTest {
        val mutations = PluginMutations()
        val entered = CompletableDeferred<Unit>()
        var followerEntered = false
        val owner = launch {
            mutations.withPlugin("alpha") {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        val waiter = launch { mutations.withPlugin("alpha") { error("cancelled waiter entered") } }
        testScheduler.runCurrent()
        waiter.cancelAndJoin()
        val follower = launch { mutations.withPlugin("alpha") { followerEntered = true } }
        testScheduler.runCurrent()
        assertFalse(followerEntered)
        owner.cancelAndJoin()
        follower.join()
        assertTrue(followerEntered)
    }

    @Test
    fun `cancelled scan releases acquired stripes without releasing active targets`() = runTest {
        val mutations = PluginMutations()
        val entered = CompletableDeferred<Unit>()
        var independentEntered = false
        var sameTargetEntered = false
        val owner = launch {
            mutations.withPlugin("alpha") {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        val scan = launch { mutations.withScan { error("scan entered with active target") } }
        testScheduler.runCurrent()
        val independent = launch { mutations.withPlugin("beta") { independentEntered = true } }
        val sameTarget = launch { mutations.withPlugin("alpha") { sameTargetEntered = true } }
        testScheduler.runCurrent()
        assertFalse(independentEntered)
        scan.cancelAndJoin()
        independent.join()
        assertTrue(independentEntered)
        assertFalse(sameTargetEntered)
        owner.cancelAndJoin()
        sameTarget.join()
        mutations.withScan { }
    }

    @Test
    fun `cancelled active scan releases every stripe`() = runTest {
        val mutations = PluginMutations()
        val entered = CompletableDeferred<Unit>()
        val scan = launch {
            mutations.withScan {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        scan.cancelAndJoin()
        mutations.withScan { }
        mutations.withPlugin("alpha") { }
        mutations.withPlugin("beta") { }
    }
}
