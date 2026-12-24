package eu.kanade.tachiyomi.ui.reader.service

import eu.kanade.tachiyomi.ui.reader.service.TtsAudioFocusPolicy.Action
import eu.kanade.tachiyomi.ui.reader.service.TtsAudioFocusPolicy.FocusChange
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.junit.jupiter.api.Test

class TtsAudioFocusPolicyTest {

    private val policy = TtsAudioFocusPolicy()

    private fun play() = policy.onTtsState(active = true, paused = false)
    private fun pausedState() = policy.onTtsState(active = true, paused = true)
    private fun stopped() = policy.onTtsState(active = false, paused = false)

    @Test
    fun `speech asks for focus once when it starts`() {
        play() shouldContainExactly listOf(Action.REQUEST_FOCUS)
        play().shouldBeEmpty()
    }

    @Test
    fun `pausing or stopping gives focus up`() {
        play()
        pausedState() shouldContainExactly listOf(Action.ABANDON_FOCUS)
        play() shouldContainExactly listOf(Action.REQUEST_FOCUS)
        stopped() shouldContainExactly listOf(Action.ABANDON_FOCUS)
    }

    @Test
    fun `a short interruption pauses, keeps the request and resumes on gain`() {
        play()
        policy.onFocusChange(FocusChange.LOSS_TRANSIENT) shouldContainExactly listOf(Action.PAUSE)
        // The viewer reports the pause this caused; focus must not be given up.
        pausedState().shouldBeEmpty()
        policy.onFocusChange(FocusChange.GAIN) shouldContainExactly listOf(Action.RESUME)
        play().shouldBeEmpty()
    }

    @Test
    fun `no resume after the person resumed or stopped during the interruption`() {
        play()
        policy.onFocusChange(FocusChange.LOSS_TRANSIENT)
        pausedState()
        play() shouldContainExactly listOf(Action.REQUEST_FOCUS)
        policy.onFocusChange(FocusChange.GAIN).shouldBeEmpty()

        policy.onFocusChange(FocusChange.LOSS_TRANSIENT)
        pausedState()
        stopped() shouldContainExactly listOf(Action.ABANDON_FOCUS)
        policy.onFocusChange(FocusChange.GAIN).shouldBeEmpty()
    }

    @Test
    fun `losing focus for good pauses without resuming`() {
        play()
        policy.onFocusChange(FocusChange.LOSS) shouldContainExactly listOf(Action.PAUSE, Action.ABANDON_FOCUS)
        pausedState().shouldBeEmpty()
        policy.onFocusChange(FocusChange.GAIN).shouldBeEmpty()
    }

    @Test
    fun `unplugged headphones pause while playing, and only then`() {
        policy.onBecomingNoisy().shouldBeEmpty()
        play()
        policy.onBecomingNoisy() shouldContainExactly listOf(Action.PAUSE)
        pausedState() shouldContainExactly listOf(Action.ABANDON_FOCUS)
        policy.onBecomingNoisy().shouldBeEmpty()
    }

    @Test
    fun `unplugging during an interruption cancels the resume`() {
        play()
        policy.onFocusChange(FocusChange.LOSS_TRANSIENT)
        pausedState()
        // Already paused, so nothing to pause; the request goes, and the later gain must not
        // start speech on the speaker.
        policy.onBecomingNoisy() shouldContainExactly listOf(Action.ABANDON_FOCUS)
        policy.onFocusChange(FocusChange.GAIN).shouldBeEmpty()
        play() shouldContainExactly listOf(Action.REQUEST_FOCUS)
    }

    @Test
    fun `a refused request pauses speech and is asked again on the next play`() {
        play()
        policy.onFocusRefused() shouldContainExactly listOf(Action.ABANDON_FOCUS, Action.PAUSE)
        pausedState().shouldBeEmpty()
        play() shouldContainExactly listOf(Action.REQUEST_FOCUS)
    }

    @Test
    fun `an interruption while not playing changes nothing`() {
        policy.onFocusChange(FocusChange.LOSS_TRANSIENT).shouldBeEmpty()
        policy.onFocusChange(FocusChange.GAIN).shouldBeEmpty()
        stopped().shouldBeEmpty()
    }
}
