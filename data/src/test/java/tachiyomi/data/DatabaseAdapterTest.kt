package tachiyomi.data

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DatabaseAdapterTest {

    @Test
    fun `AlternativeTitlesColumnAdapter preserves multi-word titles using unit separator`() {
        val titles = listOf("Lord of the Mysteries", "Vol. 1, Part 2")
        val encoded = AlternativeTitlesColumnAdapter.encode(titles)
        encoded shouldBe "Lord of the Mysteries\u001FVol. 1, Part 2"
        AlternativeTitlesColumnAdapter.decode(encoded) shouldBe titles
    }
}
