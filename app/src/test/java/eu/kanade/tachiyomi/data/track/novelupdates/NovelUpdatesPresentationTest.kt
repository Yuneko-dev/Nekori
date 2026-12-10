package eu.kanade.tachiyomi.data.track.novelupdates

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.Track
import tachiyomi.i18n.MR

class NovelUpdatesPresentationTest {
    private val tracker = NovelUpdates(100)

    @Test
    fun `reading list statuses retain their labels and unknown ids have none`() {
        val labels = mapOf(
            1L to MR.strings.reading,
            2L to MR.strings.completed,
            3L to MR.strings.on_hold,
            4L to MR.strings.dropped,
            5L to MR.strings.plan_to_read,
        )
        assertEquals(labels.keys, tracker.getStatusList().toSet())
        labels.forEach { (id, label) -> assertEquals(label, tracker.getStatus(id)) }
        assertNull(tracker.getStatus(0L))
    }

    @Test
    fun `score picker round trips every rating and displays cleared score as a dash`() {
        val track = mockk<Track>()
        val labels = tracker.getScoreList()
        assertEquals((10 downTo 1).map { it.toString() } + "", labels)
        labels.forEachIndexed { index, label ->
            val score = tracker.indexToScore(index)
            every { track.score } returns score
            assertEquals(label.toDoubleOrNull() ?: 0.0, tracker.get10PointScore(track))
            assertEquals(label.ifEmpty { "-" }, tracker.displayScore(track))
        }
    }
}
