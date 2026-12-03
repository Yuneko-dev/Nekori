package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class RegexTimeoutException : RuntimeException("Replacement rule result skipped after its wait limit")

class RegexQuarantinedException : RuntimeException("Replacement rule skipped after an earlier match was abandoned")

class RegexCapacityException : RuntimeException("Replacement rule skipped because bounded execution is unavailable")

internal const val DEFAULT_REGEX_TIMEOUT_MS = 2_000L

/**
 * Bounds the caller's wait, NOT the lifetime of Android's native matcher. Interrupting a worker is
 * best-effort only: an abandoned running task keeps its admission slot until its block really exits.
 * No replacement work runs on the caller as a fallback, and no new pool is created after a timeout.
 *
 * At most [workerCount] admitted tasks may retain inputs. A bounded handoff queue covers the instant
 * between a worker publishing its result and becoming idle; it cannot build a backlog because the
 * same admission limit counts queued and running tasks together. Admission never waits. A caller's
 * deadline starts before admission and includes worker startup/queue time.
 *
 * Timeout quarantine lasts for this instance's lifetime, including after a late success. Cancelled
 * work blocks same-key reentry only until its worker exits, unless it also exceeds the deadline.
 * Its history never evicts keys: once full, new keys fail open with capacity errors until process restart. Otherwise
 * evicting an old key could re-arm a matcher that still has native work alive. This is containment,
 * not a memory budget, a hard cancellation guarantee, or a deadline for a whole list of rules.
 */
internal class RegexTimeout<K>(
    private val workerCount: Int = 2,
    private val timeoutMs: Long = DEFAULT_REGEX_TIMEOUT_MS,
    private val quarantineLimit: Int = 128,
) : AutoCloseable {
    init {
        require(workerCount in 1..8)
        require(timeoutMs in 1..Long.MAX_VALUE / 2 / 1_000_000)
        require(quarantineLimit > 0)
    }

    private val lock = Any()
    private val tickets = mutableSetOf<Ticket<*>>()
    private val quarantined = mutableSetOf<K>()
    private var closed = false
    private val threadNumber = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        workerCount,
        workerCount,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(workerCount),
        { runnable ->
            Thread(runnable, "replacement-rule-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }

    fun <T> run(key: K, block: () -> T): T {
        ensureNotInterrupted()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val ticket = Ticket(key, deadline, block)
        synchronized(lock) {
            if (key in quarantined || tickets.any { it.key == key && it.abandoned }) {
                throw RegexQuarantinedException()
            }
            if (closed || quarantined.size >= quarantineLimit || tickets.size >= workerCount) {
                throw RegexCapacityException()
            }
            tickets += ticket
            try {
                executor.execute(ticket)
            } catch (_: RejectedExecutionException) {
                ticket.pendingBlock = null
                ticket.finished = true
                tickets -= ticket
                throw RegexCapacityException()
            }
        }
        try {
            val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
            return ticket.result.get(remaining, TimeUnit.NANOSECONDS).also { ensureNotInterrupted() }
        } catch (_: TimeoutException) {
            if (abandon(ticket, quarantine = true)) {
                try {
                    return ticket.result.get()
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
            }
            throw RegexTimeoutException()
        } catch (error: InterruptedException) {
            abandon(ticket, quarantine = false)
            Thread.currentThread().interrupt()
            throw CancellationException("Replacement rule wait interrupted").apply { initCause(error) }
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: CancellationException) {
            abandon(ticket, quarantine = false)
            throw error
        }
    }

    private fun quarantine(key: K) {
        // All callers hold lock. A full history closes admission for all unknown keys as well.
        if (quarantined.size < quarantineLimit) quarantined += key
    }

    private fun abandon(ticket: Ticket<*>, quarantine: Boolean): Boolean = synchronized(lock) {
        if (ticket.finished) return@synchronized true
        if (ticket.abandoned) return@synchronized false
        ticket.abandoned = true
        if (quarantine) quarantine(ticket.key)
        if (ticket.worker != null) {
            // Interrupt under the lifecycle lock so this cannot hit the thread's next task.
            ticket.worker?.interrupt()
        } else {
            executor.remove(ticket)
            ticket.pendingBlock = null
            ticket.finished = true
            tickets -= ticket
        }
        ticket.result.cancel(false)
        false
    }

    private inner class Ticket<T>(
        val key: K,
        val deadline: Long,
        var pendingBlock: (() -> T)?,
    ) : Runnable {
        val result = CompletableFuture<T>()
        var worker: Thread? = null
        var abandoned = false
        var finished = false

        override fun run() {
            val block = synchronized(lock) {
                if (finished) return
                worker = Thread.currentThread()
                checkNotNull(pendingBlock).also { pendingBlock = null }
            }
            // Transport failures to the waiter without logging authored pattern/input/exception text.
            // Fatal errors are also rethrown on the worker; only StackOverflowError is recoverable.
            val outcome = try {
                Result.success(block())
            } catch (error: Throwable) {
                Result.failure(error)
            }
            synchronized(lock) {
                val expired = System.nanoTime() - deadline >= 0
                if (expired) quarantine(key)
                worker = null
                finished = true
                tickets -= this
                if (!abandoned) {
                    val error = outcome.exceptionOrNull()
                    when {
                        error is Error && error !is StackOverflowError -> result.completeExceptionally(error)
                        expired -> result.completeExceptionally(RegexTimeoutException())
                        else -> outcome.fold(result::complete, result::completeExceptionally)
                    }
                }
            }
            val error = outcome.exceptionOrNull()
            if (error is Error && error !is StackOverflowError) throw error
        }
    }

    internal data class Snapshot(val outstanding: Int, val running: Int, val queued: Int, val quarantined: Int)

    internal fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(tickets.size, tickets.count { it.worker != null }, executor.queue.size, quarantined.size)
    }

    internal fun awaitTermination(timeoutMs: Long): Boolean =
        executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)

    override fun close() = synchronized(lock) {
        closed = true
        tickets.toList().forEach { abandon(it, quarantine = false) }
        executor.shutdownNow()
        Unit
    }
}

private fun ensureNotInterrupted() {
    if (Thread.currentThread().isInterrupted) throw CancellationException("Replacement rule wait interrupted")
}
