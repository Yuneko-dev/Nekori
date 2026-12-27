@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Bounded target locks; scans acquire every stripe before inspecting or migrating storage. */
internal class PluginMutations {
    private val stripes = Array(64) { Mutex() }

    suspend fun <T> withPlugin(id: String, action: suspend () -> T): T {
        // Folder collisions share ownership too, so identity validation cannot race an overwrite.
        val stripe = (pluginFolderName(id).hashCode() and Int.MAX_VALUE) % stripes.size
        return stripes[stripe].withLock { action() }
    }

    /** Ownership is non-reentrant: callers must not nest scan or plugin mutation blocks. */
    suspend fun <T> withScan(action: suspend () -> T): T {
        var acquired = 0
        try {
            // A fixed order prevents competing scans from forming a lock cycle.
            for (stripe in stripes) {
                stripe.lock()
                acquired++
            }
            return action()
        } finally {
            // Cancellation while waiting for a later stripe must release earlier acquisitions.
            repeat(acquired) { offset -> stripes[acquired - offset - 1].unlock() }
        }
    }
}
