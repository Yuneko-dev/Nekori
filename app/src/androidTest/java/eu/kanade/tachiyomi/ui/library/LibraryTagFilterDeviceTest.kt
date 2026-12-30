package eu.kanade.tachiyomi.ui.library

import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.manga.model.Manga

@RunWith(AndroidJUnit4::class)
class LibraryTagFilterDeviceTest {
    @Test
    fun exactAndFoldedChipsFilterRealRowsAfterCacheReload() = runBlocking<Unit> {
        val qa = LibraryQaFixture()
        qa.requireEmptyQa()
        val g = qa.graph
        val prefs = g.libraryPreferences
        val originalNormalize = prefs.normalizeTagsOnUpdate.get()
        val originalEnabled = prefs.tagFilterEnabled.get()
        val originalCase = prefs.tagCaseSensitive.get()
        val originalInclude = prefs.includedTags.get()
        val originalExclude = prefs.excludedTags.get()
        val vm = qa.library()
        fun settings() = LibrarySettingsViewModel(
            LibraryViewModel.LibraryType.All, g.basePreferences, prefs, g.setDisplayMode, g.setSortModeForCategory,
            g.trackerManager, g.sourceManager, g.getLibraryManga, g.librarySettingsCache,
            g.libraryAiRepository,
        )
        val first = settings()
        val warm = settings()
        try {
            prefs.normalizeTagsOnUpdate.set(false)
            prefs.tagFilterEnabled.set(true)
            prefs.includedTags.set(emptySet())
            prefs.excludedTags.set(emptySet())
            prefs.tagCaseSensitive.set(true)
            val lower = qa.insert(
                Manga.create().copy(source = 701, title = "lower", url = "/lower", genre = listOf("sci-fi")),
            )
            val upper = qa.insert(
                Manga.create().copy(source = 701, title = "upper", url = "/upper", genre = listOf("SCI-FI")),
            )
            g.getLibraryManga.refreshForced()
            qa.expectVisible(vm, lower.id, upper.id)

            val expected = mapOf("sci-fi" to 1, "SCI-FI" to 1)
            first.refreshTags(forceRefresh = true)
            withTimeout(10_000) { first.tagsFlow.first { it.toMap() == expected } }
            withTimeout(5_000) { first.tagsLoading.first { !it } }
            assertEquals(expected, g.librarySettingsCache.loadTags()?.first?.toMap())
            warm.refreshTags()
            val raw = withTimeout(10_000) { warm.tagsFlow.first { it.toMap() == expected } }
            val exact = libraryTagCounts(raw, emptySet(), emptySet(), true)
            assertEquals(expected, exact.toMap())

            val exactChip = exact.single { it.first == "SCI-FI" }.first
            warm.toggleTagIncluded(exactChip)
            qa.expectVisible(vm, upper.id)
            warm.toggleTagIncluded(exactChip)
            qa.expectVisible(vm, lower.id)
            warm.toggleTagIncluded(exactChip)
            qa.expectVisible(vm, lower.id, upper.id)

            prefs.tagCaseSensitive.set(false)
            val folded = libraryTagCounts(raw, emptySet(), emptySet(), false).single()
            assertEquals("sci-fi" to 2, folded)
            warm.toggleTagIncluded(folded.first)
            assertEquals(setOf("sci-fi"), prefs.includedTags.get())
            qa.expectVisible(vm, lower.id, upper.id)
            warm.toggleTagIncluded(folded.first)
            qa.expectVisible(vm)
            warm.toggleTagIncluded(folded.first)
            qa.expectVisible(vm, lower.id, upper.id)

            // A saved old display label must be removable, not silently mapped to a raw spelling.
            prefs.includedTags.set(setOf("Sci-fi"))
            prefs.tagCaseSensitive.set(true)
            qa.expectVisible(vm)
            assertEquals(0, libraryTagCounts(raw, prefs.includedTags.get(), emptySet(), true).toMap()["Sci-fi"])
            warm.toggleTagIncluded("Sci-fi")
            warm.toggleTagIncluded("Sci-fi")
            qa.expectVisible(vm, lower.id, upper.id)
        } finally {
            vm.viewModelScope.cancel()
            first.viewModelScope.cancel()
            warm.viewModelScope.cancel()
            prefs.normalizeTagsOnUpdate.set(originalNormalize)
            prefs.tagFilterEnabled.set(originalEnabled)
            prefs.tagCaseSensitive.set(originalCase)
            prefs.includedTags.set(originalInclude)
            prefs.excludedTags.set(originalExclude)
            qa.clean()
            // Refresh the tag cache to match the restored QA library.
            g.librarySettingsCache.saveTags(emptyList(), 0)
        }
    }
}
