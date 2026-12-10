package eu.kanade.tachiyomi.data.track.hikka

import eu.kanade.tachiyomi.data.database.models.Track
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HikkaStatusTest {
    @Test
    fun `supported statuses round trip while rereading is sent as reading`() {
        val track = Track.create(0)
        for ((local, wire) in mapOf(
            Hikka.READING to "reading",
            Hikka.COMPLETED to "completed",
            Hikka.ON_HOLD to "on_hold",
            Hikka.DROPPED to "dropped",
            Hikka.PLAN_TO_READ to "planned",
        )) {
            track.status = local
            assertEquals(wire, track.toApiStatus())
            assertEquals(local, toTrackStatus(wire))
        }
        track.status = Hikka.REREADING
        assertEquals("reading", track.toApiStatus())
    }

    @Test
    fun `unsupported states cannot silently overwrite progress`() {
        val track = Track.create(0).apply { status = -1 }
        assertThrows(NotImplementedError::class.java) { track.toApiStatus() }
        assertThrows(NotImplementedError::class.java) { toTrackStatus("rereading") }
    }
}
