package eu.kanade.tachiyomi.data.track.shikimori

import eu.kanade.tachiyomi.data.database.models.Track
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ShikimoriStatusTest {
    @Test
    fun `unknown strings sharing a known status hash are rejected`() {
        for (wire in listOf("watching", "completed", "on_hold", "dropped", "planned", "rewatching")) {
            // JVM hashes weight adjacent characters by 31: +1 followed by -31 cancels out.
            val unknown = (wire[0] + 1).toString() + (wire[1] - 31) + wire.substring(2)
            assertEquals(wire.hashCode(), unknown.hashCode())
            assertThrows(NotImplementedError::class.java) { toTrackStatus(unknown) }
        }
    }

    @Test
    fun `reading states use Shikimori wire vocabulary in both directions`() {
        val track = Track.create(0)
        for ((local, wire) in listOf(
            Shikimori.READING to "watching",
            Shikimori.COMPLETED to "completed",
            Shikimori.ON_HOLD to "on_hold",
            Shikimori.DROPPED to "dropped",
            Shikimori.PLAN_TO_READ to "planned",
            Shikimori.REREADING to "rewatching",
        )) {
            track.status = local
            assertEquals(wire, track.toShikimoriStatus())
            assertEquals(local, toTrackStatus(wire))
        }
    }

    @Test
    fun `unrecognized local and remote states are rejected`() {
        val track = Track.create(0).apply { status = -1 }
        assertThrows(NotImplementedError::class.java) { track.toShikimoriStatus() }
        assertThrows(NotImplementedError::class.java) { toTrackStatus("reading") }
    }
}
