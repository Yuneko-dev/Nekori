@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PluginMutationsTest {
    @Test
    fun `different folders sharing an old stripe progress independently`() = runTest {
        val mutations = PluginMutations()
        val firstId = "animevietsub"
        val secondId = "ln.hako.vn"
        assertNotEquals(pluginFolderName(firstId), pluginFolderName(secondId))
        assertEquals(
            (pluginFolderName(firstId).hashCode() and Int.MAX_VALUE) % 64,
            (pluginFolderName(secondId).hashCode() and Int.MAX_VALUE) % 64,
        )
        val first = launch { mutations.withPlugin(firstId) { awaitCancellation() } }
        testScheduler.runCurrent()
        var secondEntered = false
        val second = launch { mutations.withPlugin(secondId) { secondEntered = true } }
        testScheduler.runCurrent()
        assertTrue(secondEntered)
        assertFalse(first.isCompleted)
        first.cancelAndJoin()
        second.join()
    }

    @Test
    fun `cancelled waiter preserves owner and owner cancellation or failure releases ownership`() = runTest {
        val mutations = PluginMutations()
        val owner = launch { mutations.withPlugin("alpha") { awaitCancellation() } }
        testScheduler.runCurrent()
        val waiter = launch { mutations.withPlugin("alpha") { error("cancelled waiter entered") } }
        testScheduler.runCurrent()
        waiter.cancelAndJoin()
        var followerEntered = false
        val follower = launch { mutations.withPlugin("alpha") { followerEntered = true } }
        testScheduler.runCurrent()
        assertFalse(followerEntered)
        owner.cancelAndJoin()
        follower.join()
        assertTrue(followerEntered)
        assertThrows<IllegalStateException> { mutations.withPlugin("alpha") { error("rejected") } }
        mutations.withPlugin("alpha") { }
        mutations.withScan { }
    }

    @Test
    fun `scan drains owners and registered waiters then excludes new targets and scans`() = runTest {
        val mutations = PluginMutations()
        val releaseOwner = CompletableDeferred<Unit>()
        val releaseWaiter = CompletableDeferred<Unit>()
        val owner = launch { mutations.withPlugin("alpha") { releaseOwner.await() } }
        val waiter = launch { mutations.withPlugin("alpha") { releaseWaiter.await() } }
        testScheduler.runCurrent()
        var scanEntered = false
        val scan = launch {
            mutations.withScan {
                scanEntered = true
                awaitCancellation()
            }
        }
        testScheduler.runCurrent()
        var nextTargetEntered = false
        var nextScanEntered = false
        val nextTarget = launch { mutations.withPlugin("beta") { nextTargetEntered = true } }
        val nextScan = launch { mutations.withScan { nextScanEntered = true } }
        testScheduler.runCurrent()
        assertFalse(scanEntered)
        assertFalse(nextTargetEntered)
        releaseOwner.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(scanEntered)
        assertFalse(nextTargetEntered)
        releaseWaiter.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(scanEntered)
        assertFalse(nextTargetEntered)
        assertFalse(nextScanEntered)
        scan.cancelAndJoin()
        listOf(owner, waiter, nextTarget, nextScan).forEach { it.join() }
        assertTrue(nextTargetEntered)
        assertTrue(nextScanEntered)
    }

    @Test
    fun `cancelled draining scan releases admission without releasing active targets`() = runTest {
        val mutations = PluginMutations()
        val owner = launch { mutations.withPlugin("alpha") { awaitCancellation() } }
        testScheduler.runCurrent()
        val scan = launch { mutations.withScan { error("scan entered with active target") } }
        testScheduler.runCurrent()
        var independentEntered = false
        var sameTargetEntered = false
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
    fun `cancelled waiters preserve scan exclusion and scan cancellation releases admission`() = runTest {
        val mutations = PluginMutations()
        val scan = launch { mutations.withScan { awaitCancellation() } }
        testScheduler.runCurrent()
        val target = launch { mutations.withPlugin("alpha") { error("cancelled target entered") } }
        val waitingScan = launch { mutations.withScan { error("cancelled scan entered") } }
        testScheduler.runCurrent()
        target.cancelAndJoin()
        waitingScan.cancelAndJoin()
        var followerEntered = false
        val follower = launch { mutations.withPlugin("alpha") { followerEntered = true } }
        testScheduler.runCurrent()
        assertFalse(followerEntered)
        scan.cancelAndJoin()
        follower.join()
        assertTrue(followerEntered)
        mutations.withScan { }
    }

    @Test
    fun `new same folder caller waits for handed off ownership`() = runTest {
        val mutations = PluginMutations()
        val releaseOwner = CompletableDeferred<Unit>()
        val owner = launch { mutations.withPlugin("alpha") { releaseOwner.await() } }
        val waiter = launch { mutations.withPlugin("alpha") { awaitCancellation() } }
        testScheduler.runCurrent()
        releaseOwner.complete(Unit)
        owner.join()
        testScheduler.runCurrent()
        var followerEntered = false
        val follower = launch { mutations.withPlugin("alpha") { followerEntered = true } }
        testScheduler.runCurrent()
        assertFalse(followerEntered)
        waiter.cancelAndJoin()
        follower.join()
        assertTrue(followerEntered)
        mutations.withScan { }
    }
}
