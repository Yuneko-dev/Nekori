@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Dialog
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.State
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BrowseSourcePresetStateTest {
    private fun filters(value: String = "active") = FilterList(object : Filter.Text("Query", value) {})

    private fun state(
        query: String? = "old search",
        toolbarQuery: String? = query,
        appliedPresetQuery: String? = null,
    ) = State(
        listing = Listing.Search(query, filters()),
        filters = filters(),
        pendingFilters = filters("draft"),
        toolbarQuery = toolbarQuery,
        appliedPresetQuery = appliedPresetQuery,
        dialog = Dialog.Filter,
    )

    private fun preset(id: Long, query: String?) = FilterPreset(
        id = id,
        sourceId = 1,
        name = "preset-$id",
        filterState = "[]",
        searchQuery = query,
    )

    @Test
    fun `loading a preset is staged until Apply`() {
        val active = state()
        val staged = BrowseSourcePresetState.stage(active, preset(1, "saved query"), filters("preset"))

        assertEquals("old search", (staged.listing as Listing.Search).query)
        assertEquals("saved query", staged.toolbarQuery)
        assertEquals("preset", (staged.pendingFilters.single() as Filter.Text).state)

        val applied = BrowseSourcePresetState.apply(staged)
        assertEquals("saved query", (applied.listing as Listing.Search).query)
        assertEquals("saved query", applied.appliedPresetQuery)
        assertNull(applied.pendingPreset)
    }

    @Test
    fun `loading multiple presets and dismissing restores the original drafts`() {
        val active = state(query = null, toolbarQuery = null)
        val first = BrowseSourcePresetState.stage(active, preset(1, "one"), filters("one"))
        val second = BrowseSourcePresetState.stage(first, preset(2, null), filters("two"))

        val dismissed = BrowseSourcePresetState.dismiss(second)
        assertNull(dismissed.toolbarQuery)
        assertEquals("draft", (dismissed.pendingFilters.single() as Filter.Text).state)
        assertNull(dismissed.pendingPreset)
        assertEquals(active.listing.query, dismissed.listing.query)
    }

    @Test
    fun `quick chip and sheet Apply commit the same saved query`() {
        val active = state()
        val selected = preset(4, "saved query")
        val chip = BrowseSourcePresetState.applyPreset(active, selected, filters("preset"))
        val sheet = BrowseSourcePresetState.apply(
            BrowseSourcePresetState.stage(active, selected, filters("preset")),
        )

        assertEquals((sheet.listing as Listing.Search).query, (chip.listing as Listing.Search).query)
        assertEquals(sheet.appliedPresetQuery, chip.appliedPresetQuery)
        assertEquals(4L, (chip.listing as Listing.Search).filterPresetId)
        assertEquals(4L, (sheet.listing as Listing.Search).filterPresetId)
    }

    @Test
    fun `filter-only preset clears a query owned by an earlier preset`() {
        val applied = state(query = "preset query", appliedPresetQuery = "preset query")
        val loaded = BrowseSourcePresetState.stage(applied, preset(2, null), filters("new filters"))

        val result = BrowseSourcePresetState.apply(loaded)
        assertEquals("", (result.listing as Listing.Search).query)
        assertNull(result.appliedPresetQuery)

        val userSearch = BrowseSourcePresetState.applyPreset(state(query = "user search"), preset(3, null), filters())
        assertEquals("user search", (userSearch.listing as Listing.Search).query)
        assertNull(userSearch.appliedPresetQuery)
    }

    @Test
    fun `Reset stages clearing preset-owned query and Cancel preserves applied search`() {
        val applied = state(query = "preset query", appliedPresetQuery = "preset query")
        val reset = BrowseSourcePresetState.reset(applied, filters())

        assertEquals("preset query", (reset.listing as Listing.Search).query)
        assertTrue(reset.pendingPreset?.dropsQuery == true)
        assertEquals("", (BrowseSourcePresetState.apply(reset).listing as Listing.Search).query)

        val cancelled = BrowseSourcePresetState.dismiss(reset)
        assertEquals("preset query", (cancelled.listing as Listing.Search).query)
        assertEquals("preset query", cancelled.toolbarQuery)
        assertNull(cancelled.pendingPreset)
    }

    @Test
    fun `manual submission of identical text transfers ownership to user`() {
        val applied = state(query = "same", appliedPresetQuery = "same")
        val submitted = BrowseSourcePresetState.search(applied, "same", null)
        val reset = BrowseSourcePresetState.reset(submitted, filters())

        assertNull(submitted.appliedPresetQuery)
        assertNull(reset.pendingPreset)
        assertEquals("same", (BrowseSourcePresetState.apply(reset).listing as Listing.Search).query)
    }

    @Test
    fun `unsubmitted toolbar text is not searched or used by filter Apply`() {
        val edited = state(query = "committed", toolbarQuery = "draft text")
        val result = BrowseSourcePresetState.apply(edited)

        assertEquals("committed", (result.listing as Listing.Search).query)
        assertEquals("committed", result.toolbarQuery)
    }

    @Test
    fun `listing change clears preset query ownership and pending state`() {
        val pending = BrowseSourcePresetState.stage(
            state(query = "preset", appliedPresetQuery = "preset"),
            preset(1, "next"),
            filters(),
        )
        val changed = BrowseSourcePresetState.listingChanged(pending, Listing.Popular)

        assertNull(changed.pendingPreset)
        assertNull(changed.appliedPresetQuery)
        assertNull(changed.toolbarQuery)
        assertEquals(Listing.Popular, changed.listing)
    }

    @Test
    fun `unchanged Apply preserves active filterPresetId while nested group edit clears it`() {
        fun grouped(checked: Boolean) = FilterList(
            object : Filter.Group<Filter.CheckBox>("Tags", listOf(object : Filter.CheckBox("Action", checked) {})) {},
        )
        val active = State(
            listing = Listing.Search(null, grouped(true), filterPresetId = 9L),
            filters = grouped(true),
            pendingFilters = grouped(true),
            dialog = Dialog.Filter,
        )

        val unchanged = BrowseSourcePresetState.apply(active)
        assertEquals(9L, (unchanged.listing as Listing.Search).filterPresetId)

        val edited = BrowseSourcePresetState.apply(active.copy(pendingFilters = grouped(false)))
        assertNull((edited.listing as Listing.Search).filterPresetId)
    }
}
