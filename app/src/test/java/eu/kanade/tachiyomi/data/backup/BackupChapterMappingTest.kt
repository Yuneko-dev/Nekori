package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.backupChapterMapper
import eu.kanade.tachiyomi.data.backup.models.backupChapterRawMemoMapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.model.ChapterThumbnail
import kotlin.time.Instant

class BackupChapterMappingTest {

    @Test
    fun `both query shapes restore chapter state without normalizing the plugin path`() {
        val path = "//part/01/#reading"
        val rawMemo = """{ "note" : "café" }""".encodeToByteArray()
        val memo = Json.parseToJsonElement(rawMemo.decodeToString()).jsonObject
        val expected = Chapter.create().copy(
            url = path,
            name = "Interlude",
            scanlator = "Volume A",
            read = false,
            bookmark = true,
            lastPageRead = 17,
            chapterNumber = 3.25,
            sourceOrder = 21,
            dateFetch = Instant.fromEpochMilliseconds(31),
            dateUpload = Instant.fromEpochMilliseconds(41),
            lastModifiedAt = 51,
            version = 61,
            memo = memo,
            thumbnail = ChapterThumbnail("https://example.org/chapter.webp", 1.5),
        )
        val decoded = backupChapterMapper(
            101, 102, path, "Interlude", "Volume A", 3.25, Instant.fromEpochMilliseconds(41), 21, memo,
            false, true, 17, Instant.fromEpochMilliseconds(31), expected.thumbnail, 51, 61,
        )
        val raw = backupChapterRawMemoMapper(
            path, "Interlude", "Volume A", false, true, 17, 3.25, 21,
            Instant.fromEpochMilliseconds(31), Instant.fromEpochMilliseconds(41), 51, 61, rawMemo, expected.thumbnail,
        )

        assertArrayEquals(rawMemo, raw.memo)
        assertEquals(expected, raw.toChapterImpl())
        assertEquals(expected, decoded.toChapterImpl())
    }

    @Test
    fun `absent raw memo restores as an empty object`() {
        val backup =
            backupChapterRawMemoMapper(
                "chapter", "Chapter", null, true, false, 0, 1.0, 0,
                Instant.fromEpochMilliseconds(0), null, 0, 0, null, null,
            )

        assertEquals(JsonObject(emptyMap()), backup.toChapterImpl().memo)
    }
}
