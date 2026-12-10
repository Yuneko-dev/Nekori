package eu.kanade.tachiyomi.data.track.ranobedb

import eu.kanade.tachiyomi.data.track.model.TrackSearch
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test

class RanobeDbBookSummaryTest {

    private val tracker = RanobeDb(103)
    private val parser = RanobeDb::class.java.getDeclaredMethod("parseBookSummary", JsonObject::class.java)
        .apply { isAccessible = true }

    private fun parse(book: String): TrackSearch? =
        parser.invoke(tracker, Json.parseToJsonElement(book).jsonObject) as TrackSearch?

    @Test
    fun `maps book identity cover and distinct alternate titles in source order`() {
        val result = requireNotNull(
            parse(
                """
                {"id":42,"title":"English","title_orig":"Original","romaji":"Romanized","romaji_orig":"Original",
                 "image":{"filename":"cover.jpg"}}
                """.trimIndent(),
            ),
        )

        result.tracker_id shouldBe 103L
        result.remote_id shouldBe 42L
        result.title shouldBe "English"
        result.tracking_url shouldBe "https://ranobedb.org/book/42"
        result.cover_url shouldBe "https://images.ranobedb.org/cover.jpg"
        result.synonyms shouldBe listOf("Original", "Romanized")
    }

    @Test
    fun `uses romaji when title is null and ignores blank aliases and unusable images`() {
        for (image in listOf("null", "{}", """{"filename":" "}""")) {
            val result = requireNotNull(
                parse("""{"id":"7","title":null,"romaji":"Name","title_orig":" ","image":$image}"""),
            )

            result.title shouldBe "Name"
            result.synonyms shouldBe emptyList<String>()
            result.cover_url shouldBe ""
        }
    }

    @Test
    fun `rejects summaries without a usable book id or title`() {
        for (book in listOf("""{"title":"Name"}""", """{"id":"invalid","title":"Name"}""", """{"id":1}""")) {
            parse(book) shouldBe null
        }
    }
}
