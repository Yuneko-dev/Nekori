package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class RecentSearchesTest {

    @Test
    fun `a search is trimmed and goes first`() {
        RecentSearches.add(listOf("solo leveling"), "  regression ") shouldContainExactly
            listOf("regression", "solo leveling")
    }

    @Test
    fun `a blank search changes nothing`() {
        RecentSearches.add(listOf("a"), "   ") shouldContainExactly listOf("a")
    }

    @Test
    fun `a repeat in any letter case moves to the top, in its new spelling`() {
        RecentSearches.add(listOf("one", "Villain", "two"), "villain") shouldContainExactly
            listOf("villain", "one", "two")
    }

    @Test
    fun `only the newest ten are kept`() {
        val ten = (1..10).map { "q$it" }
        val after = RecentSearches.add(ten, "new")
        after.size shouldBe RecentSearches.MAX
        after.first() shouldBe "new"
        after.last() shouldBe "q9"
    }

    @Test
    fun `remove drops only that search`() {
        RecentSearches.remove(listOf("a", "b", "c"), "b") shouldContainExactly listOf("a", "c")
    }

    @Test
    fun `storage keeps commas, quotes and order`() {
        val searches = listOf("A, B and \"C\"", "back\\slash", "日本語")
        RecentSearches.decode(RecentSearches.encode(searches)) shouldContainExactly searches
    }

    @Test
    fun `an unreadable stored value reads as empty`() {
        RecentSearches.decode("not json").shouldContainExactly(emptyList())
        RecentSearches.decode("").shouldContainExactly(emptyList())
    }
}
