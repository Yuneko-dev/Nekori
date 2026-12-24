package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsSleepTimer.Request
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsSleepTimer.State
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TtsSleepTimerTest {

    private var now = 10_000L
    private val timer = TtsSleepTimer { now }

    @Test
    fun `time counts down while speaking and runs out`() {
        timer.start(Request.Time(60_000L), speaking = true)
        now += 20_000L
        assertFalse(timer.tick())
        assertEquals(State.Time(40_000L, running = true), timer.state.value)
        now += 40_000L
        assertTrue(timer.tick())
        assertEquals(State.Off, timer.state.value)
        assertFalse(timer.tick())
    }

    @Test
    fun `pausing freezes the time left`() {
        timer.start(Request.Time(60_000L), speaking = true)
        now += 15_000L
        timer.onSpeakingChanged(false)
        assertEquals(State.Time(45_000L, running = false), timer.state.value)
        now += 600_000L
        assertFalse(timer.tick())
        assertEquals(State.Time(45_000L, running = false), timer.state.value)
        timer.onSpeakingChanged(true)
        now += 44_999L
        assertFalse(timer.tick())
        now += 1L
        assertTrue(timer.tick())
    }

    @Test
    fun `a timer set while paused waits for speech`() {
        timer.start(Request.Time(30_000L), speaking = false)
        now += 100_000L
        assertFalse(timer.tick())
        timer.onSpeakingChanged(true)
        now += 30_000L
        assertTrue(timer.tick())
    }

    @Test
    fun `chapters count down and the last one ends the timer`() {
        timer.start(Request.Chapters(3), speaking = true)
        assertFalse(timer.onChapterFinished())
        assertEquals(State.Chapters(2), timer.state.value)
        assertFalse(timer.onChapterFinished())
        assertTrue(timer.onChapterFinished())
        assertEquals(State.Off, timer.state.value)
        assertFalse(timer.onChapterFinished())
    }

    @Test
    fun `time does not elapse while waiting for the next chapter`() {
        timer.start(Request.Chapters(2), speaking = true)
        now += 999_999L
        assertFalse(timer.tick())
        timer.onSpeakingChanged(false)
        assertEquals(State.Chapters(2), timer.state.value)

        timer.start(Request.Time(5_000L), speaking = true)
        now += 1_000L
        assertFalse(timer.onChapterFinished())
        now += 60_000L
        assertFalse(timer.tick())
        assertEquals(State.Time(4_000L, running = false), timer.state.value)
        timer.onSpeakingChanged(true)
        now += 4_000L
        assertTrue(timer.onChapterFinished())
        assertEquals(State.Off, timer.state.value)
    }

    @Test
    fun `starting again replaces the timer and cancel turns it off`() {
        timer.start(Request.Time(5_000L), speaking = true)
        timer.start(Request.Chapters(1), speaking = true)
        now += 10_000L
        assertFalse(timer.tick())
        assertEquals(State.Chapters(1), timer.state.value)
        timer.cancel()
        assertEquals(State.Off, timer.state.value)
        assertFalse(timer.onChapterFinished())
    }

    @Test
    fun `typed durations are checked`() {
        assertEquals(Request.Time(30 * 60_000L), TtsSleepTimer.timeRequest("0", "30"))
        assertEquals(Request.Time((23 * 60 + 59) * 60_000L), TtsSleepTimer.timeRequest("23", "59"))
        assertEquals(Request.Time(60_000L), TtsSleepTimer.timeRequest("", "1"))
        assertNull(TtsSleepTimer.timeRequest("0", "0"))
        assertNull(TtsSleepTimer.timeRequest("24", "0"))
        assertNull(TtsSleepTimer.timeRequest("1", "60"))
        assertNull(TtsSleepTimer.timeRequest("-1", "5"))
        assertNull(TtsSleepTimer.timeRequest("1.5", "0"))
    }

    @Test
    fun `typed chapter counts are checked`() {
        assertEquals(Request.Chapters(1), TtsSleepTimer.chaptersRequest("1"))
        assertEquals(Request.Chapters(999), TtsSleepTimer.chaptersRequest(" 999 "))
        assertNull(TtsSleepTimer.chaptersRequest("0"))
        assertNull(TtsSleepTimer.chaptersRequest("1000"))
        assertNull(TtsSleepTimer.chaptersRequest(""))
    }

    @Test
    fun `time left is shown rounded up to the second`() {
        assertEquals("30:00", TtsSleepTimer.formatRemaining(30 * 60_000L))
        assertEquals("0:01", TtsSleepTimer.formatRemaining(1L))
        assertEquals("1:00:00", TtsSleepTimer.formatRemaining(3_600_000L))
        assertEquals("12:34", TtsSleepTimer.formatRemaining((12 * 60 + 34) * 1000L))
    }
}
