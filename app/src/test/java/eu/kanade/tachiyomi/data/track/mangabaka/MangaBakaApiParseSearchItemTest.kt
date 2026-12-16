package eu.kanade.tachiyomi.data.track.mangabaka

import eu.kanade.tachiyomi.data.track.mangabaka.dto.MangaBakaCover
import eu.kanade.tachiyomi.data.track.mangabaka.dto.MangaBakaItem
import eu.kanade.tachiyomi.data.track.mangabaka.dto.MangaBakaItemTitle
import eu.kanade.tachiyomi.data.track.mangabaka.dto.MangaBakaPublishData
import eu.kanade.tachiyomi.data.track.mangabaka.dto.MangaBakaScaledCover
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

class MangaBakaApiParseSearchItemTest {

    private val item = MangaBakaItem(
        id = 3_000_000_001L,
        cover = MangaBakaCover(MangaBakaScaledCover("https://example.org/cover.jpg")),
        authors = listOf("First author", "Second author"),
        artists = listOf("Artist"),
        description = "  A summary.\n",
        published = MangaBakaPublishData("2026-01-02"),
        status = "releasing",
        type = "novel",
        rating = 72.125,
        titles = listOf(
            MangaBakaItemTitle("ja", emptyList(), "Original", true),
            MangaBakaItemTitle("en", emptyList(), "English", true),
            MangaBakaItemTitle("fr", emptyList(), "Original", false),
        ),
    )

    @Test
    fun `maps series identity presentation metadata and rounded score`() {
        val result = parse(item)

        result.tracker_id shouldBe 11L
        result.remote_id shouldBe 3_000_000_001L
        result.tracking_url shouldBe "https://mangabaka.org/3000000001"
        result.title shouldBe "English"
        result.synonyms shouldBe listOf("Original")
        result.summary shouldBe "A summary."
        result.score shouldBe 72.13
        result.cover_url shouldBe "https://example.org/cover.jpg"
        result.start_date shouldBe "2026-01-02"
        result.publishing_status shouldBe "releasing"
        result.publishing_type shouldBe "Novel"
        result.authors shouldBe listOf("First author", "Second author")
        result.artists shouldBe listOf("Artist")
    }

    @Test
    fun `maps absent metadata to display defaults and preserves uppercase type`() {
        val result = parse(
            item.copy(
                cover = MangaBakaCover(MangaBakaScaledCover(null)),
                authors = null,
                artists = null,
                description = null,
                published = MangaBakaPublishData(null),
                type = "ONA",
                rating = null,
                titles = null,
            ),
        )

        result.title shouldBe "ID: 3000000001 - Could not find name! (report on the MangaBaka Discord)"
        result.synonyms shouldBe emptyList<String>()
        result.summary shouldBe ""
        result.score shouldBe -1.0
        result.cover_url shouldBe ""
        result.start_date shouldBe ""
        result.publishing_type shouldBe "ONA"
        result.authors shouldBe emptyList<String>()
        result.artists shouldBe emptyList<String>()
    }

    @Test
    fun `preserves an empty publishing type`() {
        parse(item.copy(type = "")).publishing_type shouldBe ""
    }

    private fun parse(item: MangaBakaItem): TrackSearch {
        val api = MangaBakaApi(11L, OkHttpClient(), mockk(), Json { ignoreUnknownKeys = true })
        val method = MangaBakaApi::class.java.getDeclaredMethod("parseSearchItem", MangaBakaItem::class.java)
        method.isAccessible = true
        return method.invoke(api, item) as TrackSearch
    }
}
