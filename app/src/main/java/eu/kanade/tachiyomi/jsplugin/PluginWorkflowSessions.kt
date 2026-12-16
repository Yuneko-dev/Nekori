package eu.kanade.tachiyomi.jsplugin

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.atomic.AtomicBoolean

/** Navigation leases only. The shared API is the sole owner of all setting values. */
@Inject
@SingleIn(AppScope::class)
class PluginWorkflowSessions(@AppCoroutineScope private val scope: CoroutineScope) {
    private class Entry(val source: JsSource, val token: String, var leases: Int = 1)

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()

    suspend fun acquire(source: JsSource, sessionId: String? = null): Lease {
        synchronized(lock) {
            entries[sessionId]?.takeIf { it.source.sourceEpoch == source.sourceEpoch && it.source.isActive }?.let {
                it.leases++
                return Lease(it.source, it.token)
            }
        }
        // Unknown process-restored/foreign tokens start a new workflow only at this entry boundary.
        val creation = scope.async(Dispatchers.IO) { Entry(source, source.beginSession()) }
        val entry = try {
            creation.await()
        } catch (error: CancellationException) {
            // A committed sessionBegin may outlive the departing waiter. Observe its real
            // result and close it, rather than leaking an unreachable settings bag.
            scope.launch(Dispatchers.IO) {
                runCatching { creation.await() }.onSuccess { abandoned ->
                    runCatching { abandoned.source.endSession(abandoned.token) }
                }
            }
            throw error
        }
        synchronized(lock) { entries[entry.token] = entry }
        return try {
            currentCoroutineContext().ensureActive()
            Lease(entry.source, entry.token)
        } catch (error: Throwable) {
            release(entry)
            throw error
        }
    }

    inner class Lease internal constructor(base: JsSource, val sessionId: String) : AutoCloseable {
        private val closed = AtomicBoolean()
        val source: JsSource = base.forSession(sessionId)

        fun retain(): Lease = synchronized(lock) {
            val entry = checkNotNull(entries[sessionId]) { "Plugin workflow closed" }
            check(!closed.get() && entry.source.sourceEpoch == source.sourceEpoch && source.isActive) {
                "Plugin workflow closed"
            }
            entry.leases++
            Lease(entry.source, entry.token)
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                val entry = synchronized(lock) { entries[sessionId] }
                if (entry != null && entry.source.sourceEpoch == source.sourceEpoch) release(entry)
            }
        }
    }

    private fun release(entry: Entry) {
        val end = synchronized(lock) {
            if (entries[entry.token] !== entry) return
            check(entry.leases > 0)
            if (--entry.leases != 0) {
                false
            } else {
                entries.remove(entry.token)
                true
            }
        }
        if (end) {
            scope.launch(Dispatchers.IO) {
                runCatching { entry.source.endSession(entry.token) }
                    .onFailure { logcat { "Plugin workflow cleanup failed (${it.javaClass.simpleName})" } }
            }
        }
    }
}

/** A screen can show local data before the first live request, then share one lease across retries/prefetch. */
internal class ScreenPluginWorkflow(
    private val acquire: suspend (JsSource) -> PluginWorkflowSessions.Lease,
) : AutoCloseable {
    private val mutex = Mutex()

    @Volatile private var closed = false

    @Volatile private var lease: PluginWorkflowSessions.Lease? = null
    val sessionId get() = lease?.sessionId
    val source get() = lease?.source

    suspend fun bind(plugin: JsSource): JsSource = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (closed) throw CancellationException("Screen closed")
        lease?.let {
            check(it.source.sourceEpoch == plugin.sourceEpoch && it.source.isActive) { "Plugin source was replaced" }
            return@withLock it.source
        }
        val acquired = acquire(plugin)
        synchronized(this) {
            if (closed) {
                acquired.close()
                throw CancellationException("Screen closed")
            }
            lease = acquired
        }
        acquired.source
    }

    override fun close() {
        synchronized(this) {
            closed = true
            lease.also { lease = null }
        }?.close()
    }
}
