package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Serializes stop/start through the previous run's checkpoint, including a cancelled waiting run. */
internal class TranslationQueueRunner(
    private val scope: CoroutineScope,
    private val hasWork: () -> Boolean,
    private val onRunningChanged: (Boolean) -> Unit,
    private val process: suspend () -> Unit,
) {
    private val lock = Any()
    private var job: Job? = null
    private var lastJob: Job? = null

    fun start(): Unit = synchronized(lock) {
        if (job?.isActive == true || !hasWork()) return@synchronized
        val previous = lastJob
        scope.launch(start = CoroutineStart.LAZY) {
            var completed = false
            try {
                // A cancelled waiter must still hold back its successor until the old writer settles.
                withContext(NonCancellable) { previous?.join() }
                coroutineContext.ensureActive()
                process()
                completed = true
            } finally {
                synchronized(lock) {
                    if (job === coroutineContext[Job]) {
                        job = null
                        onRunningChanged(false)
                        // Close the empty-queue/enqueue race without reviving an explicitly stopped run.
                        if (completed && isActive && hasWork()) start()
                    }
                }
            }
        }.also {
            job = it
            lastJob = it
            // WorkManager must see running synchronously, even while the old checkpoint is settling.
            onRunningChanged(true)
            it.start()
        }
        Unit
    }

    fun stop() = synchronized(lock) {
        job?.cancel()
        job = null
        onRunningChanged(false)
    }

    fun isRunning(): Boolean = synchronized(lock) { job?.isActive == true }
}
