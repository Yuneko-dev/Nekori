package eu.kanade.tachiyomi.data.backup.restore.restorers

import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.library.service.LibraryPreferences

class CategoryPreferenceRestoreTest {
    private val store = InMemoryPreferenceStore()
    private val categories = mockk<GetCategories>()
    private val restorer = PreferenceRestorer(mockk(), categories, store)
    private val defaultKey = LibraryPreferences.DEFAULT_CATEGORY_PREF_KEY
    private val updateKey = "library_update_categories"

    @Test
    fun `restore maps the default and merges only resolved update categories into local selection`() = runTest {
        val saved = BackupCategory("Reading", id = 7)
        val gone = BackupCategory("Dropped", id = 8)
        coEvery { categories.await() } returns listOf(saved.toCategory(42))
        store.getStringSet(updateKey).set(setOf("19"))

        restorer.restorePreferences(
            listOf(
                BackupPreference(defaultKey, IntPreferenceValue(7)),
                BackupPreference(updateKey, StringSetPreferenceValue(setOf("7", "8", "999"))),
            ),
            store,
            listOf(saved, gone),
        ) shouldBe emptyList<String>()

        store.getInt(defaultKey).get() shouldBe 42
        store.getStringSet(updateKey).get() shouldBe setOf("19", "42")
    }

    @Test
    fun `missing category metadata preserves local preferences instead of copying foreign ids`() = runTest {
        store.getInt(defaultKey).set(10)
        store.getStringSet(updateKey).set(setOf("10"))

        restorer.restorePreferences(
            listOf(
                BackupPreference(defaultKey, IntPreferenceValue(7)),
                BackupPreference(updateKey, StringSetPreferenceValue(setOf("7"))),
            ),
            store,
        ) shouldBe emptyList<String>()

        store.getInt(defaultKey).get() shouldBe 10
        store.getStringSet(updateKey).get() shouldBe setOf("10")
    }
}
