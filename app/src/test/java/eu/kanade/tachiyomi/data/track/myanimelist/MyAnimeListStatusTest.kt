package eu.kanade.tachiyomi.data.track.myanimelist

import eu.kanade.tachiyomi.data.database.models.Track
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MyAnimeListStatusTest {
    @Test
    fun `ordinary list statuses round trip without losing progress state`() {
        val track = Track.create(0)
        for ((status, wire) in mapOf(
            MyAnimeList.READING to "reading",
            MyAnimeList.ON_HOLD to "on_hold",
            MyAnimeList.COMPLETED to "completed",
            MyAnimeList.PLAN_TO_READ to "plan_to_read",
            MyAnimeList.DROPPED to "dropped",
        )) {
            track.status = status
            assertEquals(wire, track.toMyAnimeListStatus())
            assertEquals(status, getStatus(wire))
        }
    }

    @Test
    fun `rereading exports as reading while unknown local states have no wire value`() {
        val track = Track.create(0).apply { status = MyAnimeList.REREADING }
        assertEquals("reading", track.toMyAnimeListStatus())
        track.status = -1
        assertNull(track.toMyAnimeListStatus())
        assertEquals(MyAnimeList.READING, getStatus(null))
        assertEquals(MyAnimeList.READING, getStatus("unknown"))
    }
}
