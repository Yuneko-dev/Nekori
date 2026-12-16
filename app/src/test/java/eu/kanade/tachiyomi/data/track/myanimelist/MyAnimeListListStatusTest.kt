package eu.kanade.tachiyomi.data.track.myanimelist

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALListItemStatus
import io.mockk.mockk
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.time.LocalDate
import java.time.ZoneId

class MyAnimeListListStatusTest {
    private val api = MyAnimeListApi(8, OkHttpClient(), mockk(), Json { ignoreUnknownKeys = true })
    private val item = MALListItemStatus(
        isRereading = false,
        status = "completed",
        numChaptersRead = 12.5,
        score = 9,
        startDate = null,
        finishDate = null,
    )

    private fun parse(status: MALListItemStatus, track: Track = Track.create(8)): Track {
        val method = MyAnimeListApi::class.java.getDeclaredMethod(
            "parseMangaItem",
            MALListItemStatus::class.java,
            Track::class.java,
        )
        method.isAccessible = true
        try {
            return method.invoke(api, status, track) as Track
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun midnight(year: Int, month: Int, day: Int) =
        LocalDate.of(year, month, day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun `list status updates progress and score but preserves omitted dates`() {
        val track = Track.create(8).apply {
            started_reading_date = 123L
            finished_reading_date = 456L
        }

        assertSame(track, parse(item, track))
        assertEquals(MyAnimeList.COMPLETED, track.status)
        assertEquals(12.5, track.last_chapter_read)
        assertEquals(9.0, track.score)
        assertEquals(123L, track.started_reading_date)
        assertEquals(456L, track.finished_reading_date)
    }

    @Test
    fun `rereading overrides status and partial dates use the first day`() {
        val result = parse(item.copy(isRereading = true, startDate = "2020", finishDate = "2021-05"))

        assertEquals(MyAnimeList.REREADING, result.status)
        assertEquals(midnight(2020, 1, 1), result.started_reading_date)
        assertEquals(midnight(2021, 5, 1), result.finished_reading_date)
    }

    @Test
    fun `full date keeps the specified calendar day`() {
        assertEquals(midnight(2024, 2, 29), parse(item.copy(startDate = "2024-02-29")).started_reading_date)
    }

    @Test
    fun `unsupported date precision is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { parse(item.copy(finishDate = "202401")) }
    }
}
