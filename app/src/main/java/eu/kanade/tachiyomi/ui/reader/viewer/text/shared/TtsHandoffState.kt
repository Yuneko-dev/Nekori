package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface TtsHandoffOutcome<out P> {
    data class Ready<P>(val value: P) : TtsHandoffOutcome<P>

    data object RetryableFailure : TtsHandoffOutcome<Nothing>

    data object NoNext : TtsHandoffOutcome<Nothing>
}

/** Main-thread owned preparation shared by native TTS progress and the WebView load threshold. */
class TtsHandoffState<P>(
    private val scope: CoroutineScope,
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS,
    private val nowMs: () -> Long = { System.nanoTime() / NANOS_PER_MILLISECOND },
) {

    private class Attempt<P>(
        scope: CoroutineScope,
        retryCooldownMs: Long,
        nowMs: () -> Long,
        prepare: suspend () -> TtsHandoffOutcome<P>,
    ) {
        var retryAtMs: Long? = null

        val task: Deferred<TtsHandoffOutcome<P>> = scope.async(start = CoroutineStart.LAZY) {
            val outcome = try {
                prepare()
            } catch (error: CancellationException) {
                // A source can throw CancellationException while the reader's owner remains active.
                // Treat that as a retryable preparation failure, but never swallow real Stop/scope cancel.
                currentCoroutineContext().ensureActive()
                TtsHandoffOutcome.RetryableFailure
            }
            if (outcome == TtsHandoffOutcome.RetryableFailure) {
                retryAtMs = nowMs() + retryCooldownMs
            }
            outcome
        }
    }

    private var anchorChapterId: Long? = null
    private var attempt: Attempt<P>? = null

    init {
        require(retryCooldownMs >= 0) { "Retry cooldown must not be negative" }
    }

    fun prefetch(
        anchorChapterId: Long,
        progress: Float,
        threshold: Float,
        prepare: suspend () -> TtsHandoffOutcome<P>,
    ) {
        if (progress < threshold) return
        if (this.anchorChapterId == anchorChapterId) {
            val current = attempt ?: return
            val retryAtMs = current.retryAtMs
            if (!current.task.isCompleted || retryAtMs == null || nowMs() < retryAtMs) return
        }

        cancel()
        this.anchorChapterId = anchorChapterId
        val newAttempt = Attempt(scope, retryCooldownMs, nowMs, prepare)
        attempt = newAttempt
        // Publish the claim before starting: Main.immediate may run preparation synchronously.
        newAttempt.task.start()
    }

    suspend fun take(anchorChapterId: Long): P? {
        if (this.anchorChapterId != anchorChapterId) {
            cancel()
            return null
        }
        val pending = attempt ?: return null
        return try {
            (pending.task.await() as? TtsHandoffOutcome.Ready)?.value
        } finally {
            pending.task.cancel()
            if (attempt === pending) {
                attempt = null
                this.anchorChapterId = null
            }
        }
    }

    fun cancel() {
        attempt?.task?.cancel()
        attempt = null
        anchorChapterId = null
    }

    private companion object {
        const val DEFAULT_RETRY_COOLDOWN_MS = 30_000L
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
