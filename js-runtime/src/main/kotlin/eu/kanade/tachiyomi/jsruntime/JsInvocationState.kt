package eu.kanade.tachiyomi.jsruntime

/** Only serializes synchronous event enqueueing, never execution/settings/storage/finalization. */
internal class JsInvocationState(
    private val emit: (cancel: Boolean) -> Unit,
    private val onCancelFailure: () -> Unit = {},
) {
    private enum class Phase { CREATED, EMITTING, SENT, FINISHED }

    private var phase = Phase.CREATED
    private var cancelRequested = false

    @Synchronized
    fun send(isActive: () -> Boolean): Boolean {
        if (phase != Phase.CREATED) return false
        if (!isActive()) {
            phase = Phase.FINISHED
            return false
        }
        phase = Phase.EMITTING
        try {
            emit(false)
        } catch (error: Exception) {
            phase = Phase.FINISHED
            throw error
        }
        if (phase == Phase.EMITTING) {
            phase = Phase.SENT
            if (cancelRequested) cancel()
        }
        return true
    }

    @Synchronized
    fun cancel() {
        when (phase) {
            Phase.CREATED -> phase = Phase.FINISHED
            Phase.EMITTING -> cancelRequested = true // Reentrant cancellation during enqueue.
            Phase.SENT -> {
                phase = Phase.FINISHED
                try {
                    emit(true)
                } catch (_: Exception) {
                    onCancelFailure()
                }
            }
            Phase.FINISHED -> Unit
        }
    }

    @Synchronized
    fun complete() {
        phase = Phase.FINISHED
    }
}
