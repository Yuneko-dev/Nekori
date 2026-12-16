package eu.kanade.tachiyomi.data.track.myanimelist

import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALAlternativeTitles
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALAuthor
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALAuthorNode
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALManga
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALMangaCovers
import io.mockk.mockk
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MyAnimeListSearchItemTest {
    private val item = MALManga(
        id = 421,
        title = "Night train",
        numChapters = 37,
        covers = null,
        status = "currently_publishing",
        mediaType = "light_novel",
        startDate = null,
    )

    private fun parse(item: MALManga): TrackSearch {
        val api = MyAnimeListApi(8, OkHttpClient(), mockk(), Json { ignoreUnknownKeys = true })
        val method = MyAnimeListApi::class.java.getDeclaredMethod("parseSearchItem", MALManga::class.java)
        method.isAccessible = true
        return method.invoke(api, item) as TrackSearch
    }

    @Test
    fun `maps search metadata and separates credited writers from art only contributors`() {
        val result = parse(
            item.copy(
                synopsis = "An overnight journey",
                mean = 8.25,
                covers = MALMangaCovers("https://example.org/large.jpg"),
                startDate = "2020-05",
                alternativeTitles = MALAlternativeTitles(listOf("Alias"), "English", "Japanese"),
                authors = listOf(
                    MALAuthorNode(MALAuthor(1, "A", "Writer"), "Story"),
                    MALAuthorNode(MALAuthor(2, "Illustrator", ""), "Art"),
                    MALAuthorNode(MALAuthor(3, "", "Creator"), "Story & Art"),
                    MALAuthorNode(MALAuthor(4, "An", "Editor"), "Editor"),
                    MALAuthorNode(MALAuthor(5, "", ""), "Story"),
                    MALAuthorNode(MALAuthor(6, "", ""), "Art"),
                ),
            ),
        )

        assertEquals(8L, result.tracker_id)
        assertEquals(421L, result.remote_id)
        assertEquals("Night train", result.title)
        assertEquals("https://myanimelist.net/manga/421", result.tracking_url)
        assertEquals("An overnight journey", result.summary)
        assertEquals(37L, result.total_chapters)
        assertEquals(8.25, result.score)
        assertEquals("https://example.org/large.jpg", result.cover_url)
        assertEquals("currently publishing", result.publishing_status)
        assertEquals("light novel", result.publishing_type)
        assertEquals("2020-05", result.start_date)
        assertEquals(listOf("Alias", "English", "Japanese"), result.synonyms)
        assertEquals(listOf("A Writer", "Creator"), result.authors)
        assertEquals(listOf("Illustrator"), result.artists)
    }

    @Test
    fun `absent metadata produces empty display values`() {
        val result = parse(item)

        assertEquals("", result.cover_url)
        assertEquals("", result.start_date)
        assertEquals(emptyList<String>(), result.synonyms)
        assertEquals(emptyList<String>(), result.authors)
        assertEquals(emptyList<String>(), result.artists)
    }

    @Test
    fun `missing localized titles preserve their positions after synonyms`() {
        val result = parse(item.copy(alternativeTitles = MALAlternativeTitles(listOf("Alias"))))

        assertEquals(listOf("Alias", "", ""), result.synonyms)
    }
}
