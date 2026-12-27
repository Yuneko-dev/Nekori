@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.jsplugin

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Active folder ownership only; scans close admission and wait for all owners and waiters. */
internal class PluginMutations {
    private class Target(val mutex: Mutex = Mutex(), var references: Int = 0)

    private val admission = Mutex()
    private val targets = mutableMapOf<String, Target>()
    private var idle = CompletableDeferred(Unit)

    suspend fun <T> withPlugin(id: String, action: suspend () -> T): T {
        // Key actual folders so an identity collision cannot race a physical overwrite.
        val folder = pluginFolderName(id)
        val target = admission.withLock {
            synchronized(targets) {
                if (targets.isEmpty()) idle = CompletableDeferred()
                targets.getOrPut(folder) { Target() }.also { it.references++ }
            }
        }
        try {
            return target.mutex.withLock { action() }
        } finally {
            // Include queued callers in lifetime; cleanup must also work after cancellation.
            synchronized(targets) {
                if (--target.references == 0) targets.remove(folder)
                if (targets.isEmpty()) idle.complete(Unit)
            }
        }
    }

    /** Ownership is non-reentrant: callers must not nest scan or plugin mutation blocks. */
    suspend fun <T> withScan(action: suspend () -> T): T = admission.withLock {
        val drained = synchronized(targets) { idle }
        drained.await()
        action()
    }
}
