package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupTracking
import eu.kanade.tachiyomi.data.backup.models.backupTrackMapper
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.track.model.Track

class BackupTrackingCompatibilityTest {

    @Test
    fun `legacy remote id remains authoritative when both wire fields are present`() {
        // Fields 1 (tracker), 2 (library), 3 (legacy remote id), and 100 (modern remote id).
        val bytes = byteArrayOf(0x08, 101, 0x10, 23, 0x18, 42, 0xa0.toByte(), 0x06, 99)
        val track = ProtoBuf.decodeFromByteArray(BackupTracking.serializer(), bytes).getTrackImpl()

        assertEquals(101L, track.trackerId)
        assertEquals(23L, track.libraryId)
        assertEquals(42L, track.remoteId)
    }

    @Test
    fun `modern tracking backup retains wide remote id and reading state without local row ids`() {
        val remoteId = Int.MAX_VALUE.toLong() + 1
        val backup = backupTrackMapper(
            71L, 82L, 101L, remoteId, null, "Novel", 12.5, 300L, 2L, 8.25,
            "https://example.org/title", 123L, 456L, true,
        )
        val bytes = ProtoBuf.encodeToByteArray(BackupTracking.serializer(), backup)
        val restored = ProtoBuf.decodeFromByteArray(BackupTracking.serializer(), bytes).getTrackImpl()

        assertEquals(
            Track(
                id = -1,
                mangaId = -1,
                trackerId = 101,
                remoteId = remoteId,
                libraryId = 0,
                title = "Novel",
                lastChapterRead = 12.5,
                totalChapters = 300,
                status = 2,
                score = 8.25,
                remoteUrl = "https://example.org/title",
                startDate = 123,
                finishDate = 456,
                private = true,
            ),
            restored,
        )
    }
}
