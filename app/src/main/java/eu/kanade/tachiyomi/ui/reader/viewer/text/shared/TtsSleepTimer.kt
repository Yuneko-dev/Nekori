package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Ends text-to-speech after a set time spent speaking or a set number of finished chapters.
 * Time only runs while speech plays: pausing freezes it.
 */
class TtsSleepTimer(private val clock: () -> Long) {

    sealed interface State {
        data object Off : State

        /** [remainingMs] left; [running] while speech plays. */
        data class Time(val remainingMs: Long, val running: Boolean) : State

        /** [remaining] chapters to finish, the current one included. */
        data class Chapters(val remaining: Int) : State
    }

    sealed interface Request {
        data class Time(val durationMs: Long) : Request
        data class Chapters(val count: Int) : Request
    }

    private val _state = MutableStateFlow<State>(State.Off)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Set while time runs: the clock reading it started at and the time left then. */
    private var runningSince: Long? = null
    private var remainingAtStart = 0L

    fun start(request: Request, speaking: Boolean) {
        when (request) {
            is Request.Time -> {
                require(request.durationMs > 0) { "durationMs must be positive" }
                remainingAtStart = request.durationMs
                runningSince = if (speaking) clock() else null
                _state.value = State.Time(request.durationMs, speaking)
            }
            is Request.Chapters -> {
                require(request.count > 0) { "count must be positive" }
                runningSince = null
                _state.value = State.Chapters(request.count)
            }
        }
    }

    fun cancel() {
        runningSince = null
        _state.value = State.Off
    }

    /** Speech started or stopped playing; time only counts while it plays. */
    fun onSpeakingChanged(speaking: Boolean) {
        val current = _state.value as? State.Time ?: return
        if (speaking == current.running) return
        if (speaking) {
            remainingAtStart = current.remainingMs
            runningSince = clock()
            _state.value = current.copy(running = true)
        } else {
            val left = remaining()
            runningSince = null
            remainingAtStart = left
            _state.value = State.Time(left, running = false)
        }
    }

    /** Updates the time left; true once it has run out (the timer is then off). */
    fun tick(): Boolean {
        val current = _state.value as? State.Time ?: return false
        if (!current.running) return false
        val left = remaining()
        if (left <= 0L) {
            cancel()
            return true
        }
        _state.value = current.copy(remainingMs = left)
        return false
    }

    /** A chapter finished; true when it was the last one to read (the timer is then off). */
    fun onChapterFinished(): Boolean {
        // The last utterance may end after the deadline but before the next one-second tick.
        if (tick()) return true
        onSpeakingChanged(false)
        val current = _state.value as? State.Chapters ?: return false
        if (current.remaining <= 1) {
            cancel()
            return true
        }
        _state.value = State.Chapters(current.remaining - 1)
        return false
    }

    private fun remaining(): Long {
        val since = runningSince ?: return remainingAtStart
        return (remainingAtStart - (clock() - since)).coerceAtLeast(0L)
    }

    companion object {
        const val MAX_HOURS = 23
        const val MAX_CHAPTERS = 999

        /** The time request for [hours] and [minutes] as typed, or null if out of range. */
        fun timeRequest(hours: String, minutes: String): Request.Time? {
            val h = hours.trim().ifEmpty { "0" }.toIntOrNull() ?: return null
            val m = minutes.trim().ifEmpty { "0" }.toIntOrNull() ?: return null
            if (h !in 0..MAX_HOURS || m !in 0..59) return null
            val total = h * 60 + m
            if (total < 1) return null
            return Request.Time(total * 60_000L)
        }

        /** The chapters request for [count] as typed, or null if out of range. */
        fun chaptersRequest(count: String): Request.Chapters? {
            val n = count.trim().toIntOrNull() ?: return null
            return if (n in 1..MAX_CHAPTERS) Request.Chapters(n) else null
        }

        /** "1:05:00", "12:34" or "0:59" for [ms] left, rounded up to the second. */
        fun formatRemaining(ms: Long): String {
            val totalSeconds = (ms + 999) / 1000
            val h = totalSeconds / 3600
            val m = (totalSeconds % 3600) / 60
            val s = totalSeconds % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
        }
    }
}
