package eu.kanade.tachiyomi.util.source

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ExternalActionUrlTest {
    @Test
    fun `external links retain explicit scheme and use the base scheme for network paths`() {
        val base = "http://catalog.example/"
        for ((input, expected) in listOf(
            " https://book.example/#id " to "https://book.example/#id",
            "http://book.example/" to "http://book.example/",
            "//book.example/page" to "http://book.example/page",
        )) {
            assertEquals(expected, resolveRelativeUrl(base, input))
        }
    }

    @Test
    fun `legacy external action picks the last embedded destination and repairs its scheme`() {
        for ((input, expected) in listOf(
            "https//a.example" to "https://a.example",
            "http//b.example" to "http://b.example",
            "jump/https://old.example/http//new.example" to "http://new.example",
            "jump/https//new.example" to "https://new.example",
            "jump/http://new.example" to "http://new.example",
        )) {
            assertEquals(expected, resolveRelativeUrl("https://catalog.example", input))
        }
    }
}
