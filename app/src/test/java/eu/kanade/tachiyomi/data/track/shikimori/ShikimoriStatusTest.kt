package eu.kanade.tachiyomi.data.track.shikimori

import eu.kanade.tachiyomi.data.database.models.Track
import mihon.graphql.shikimori.ShikimoriGetLibMangaQuery
import mihon.graphql.shikimori.type.UserRateStatusEnum
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ShikimoriStatusTest {

    @Test
    fun `unknown strings sharing a known status hash map to UNKNOWN__ and are rejected`() {
        for (status in UserRateStatusEnum.knownEntries) {
            val wire = status.rawValue
            // JVM hashes weight adjacent characters by 31: +1 followed by -31 cancels out.
            val unknown = (wire[0] + 1).toString() + (wire[1] - 31) + wire.substring(2)
            assertEquals(wire.hashCode(), unknown.hashCode())

            val parsed = UserRateStatusEnum.safeValueOf(unknown)
            assertEquals(UserRateStatusEnum.UNKNOWN__, parsed)
            assertThrows(NotImplementedError::class.java) {
                sampleManga(parsed).toTrack(4L)
            }
        }
    }

    @Test
    fun `reading states use Shikimori UserRateStatusEnum vocabulary in both directions`() {
        val track = Track.create(4L)
        for ((local, enumStatus) in listOf(
            Shikimori.READING to UserRateStatusEnum.watching,
            Shikimori.COMPLETED to UserRateStatusEnum.completed,
            Shikimori.ON_HOLD to UserRateStatusEnum.on_hold,
            Shikimori.DROPPED to UserRateStatusEnum.dropped,
            Shikimori.PLAN_TO_READ to UserRateStatusEnum.planned,
            Shikimori.REREADING to UserRateStatusEnum.rewatching,
        )) {
            track.status = local
            assertEquals(enumStatus.rawValue, track.toShikimoriStatus())
            assertEquals(local, sampleManga(enumStatus).toTrack(4L).status)
        }
    }

    @Test
    fun `unrecognized local and remote states are rejected`() {
        val track = Track.create(4L).apply { status = -1 }
        assertThrows(NotImplementedError::class.java) { track.toShikimoriStatus() }
        assertEquals(UserRateStatusEnum.UNKNOWN__, UserRateStatusEnum.safeValueOf("reading"))
        assertThrows(NotImplementedError::class.java) {
            sampleManga(UserRateStatusEnum.UNKNOWN__).toTrack(4L)
        }
    }

    private fun sampleManga(status: UserRateStatusEnum) = ShikimoriGetLibMangaQuery.Manga(
        id = "123",
        url = "https://shikimori.io/mangas/123",
        name = "Sample",
        russian = null,
        english = null,
        japanese = null,
        synonyms = emptyList(),
        chapters = 10,
        userRate = ShikimoriGetLibMangaQuery.UserRate(
            id = "456",
            chapters = 3,
            status = status,
            score = 8,
        ),
    )
}
