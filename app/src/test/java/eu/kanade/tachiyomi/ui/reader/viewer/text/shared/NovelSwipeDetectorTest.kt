package eu.kanade.tachiyomi.ui.reader.viewer.text.shared

import android.view.MotionEvent
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelSwipeDetectorTest {

    @Test
    fun `horizontal flings navigate exactly once in the drag direction`() {
        val start = event(400f, 300f)
        assertFling(start, event(650f, 350f), 450f, listOf("previous"))
        assertFling(start, event(150f, 250f), -450f, listOf("next"))
    }

    @Test
    fun `incomplete short slow and diagonal gestures leave navigation untouched`() {
        val end = event(300f, 300f)
        assertFling(null, end, 450f, emptyList())
        assertFling(event(150f, 300f), end, 450f, emptyList())
        assertFling(event(600f, 300f), end, -200f, emptyList())
        assertFling(event(0f, 100f), end, 450f, emptyList())
    }

    private fun event(x: Float, y: Float): MotionEvent = mockk {
        every { this@mockk.x } returns x
        every { this@mockk.y } returns y
    }

    private fun assertFling(start: MotionEvent?, end: MotionEvent, velocity: Float, expected: List<String>) {
        val actions = mutableListOf<String>()
        val handled = handleNovelFlingGesture(
            start,
            end,
            velocity,
            0f,
            onPrevious = { actions += "previous" },
            onNext = { actions += "next" },
        )
        assertEquals(expected, actions)
        assertEquals(expected.isNotEmpty(), handled)
    }
}
