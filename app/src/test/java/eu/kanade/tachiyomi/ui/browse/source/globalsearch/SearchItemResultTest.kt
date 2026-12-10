package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

class SearchItemResultTest {
    private val visibilityCases = listOf(
        SearchItemResult.Loading to false,
        SearchItemResult.Error(IllegalStateException("search failed")) to false,
        SearchItemResult.Success(emptyList()) to false,
        SearchItemResult.Success(listOf(Manga.create())) to true,
    )

    @Test
    fun `all source rows are visible when the results filter is off`() {
        for ((row, _) in visibilityCases) {
            assertEquals(true, row.isVisible(onlyShowHasResults = false), row.toString())
        }
    }

    @Test
    fun `only successful searches with matches are visible when the results filter is on`() {
        for ((row, hasMatches) in visibilityCases) {
            assertEquals(hasMatches, row.isVisible(onlyShowHasResults = true), row.toString())
        }
    }
}
