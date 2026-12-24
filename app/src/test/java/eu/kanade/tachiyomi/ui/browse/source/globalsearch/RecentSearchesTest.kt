package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference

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

    @Test
    fun `recent searches are app state and excluded from ordinary and sensitive backups`() {
        val store = InMemoryPreferenceStore()
        val history = SourcePreferences(store).novelRecentSearches
        history.set(listOf("private reading interests"))
        Preference.isAppState(history.key()) shouldBe true

        val backupCreator = PreferenceBackupCreator(mockk(), store)
        for (includePrivate in listOf(false, true)) {
            backupCreator.createApp(includePrivate).map { it.key }.contains(history.key()) shouldBe false
        }
    }
}
