package eu.kanade.tachiyomi.ui.browse.source.browse

import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Dialog
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.PendingPreset
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.State

/** Pure production transitions shared by the filter sheet and quick preset chips. */
internal object BrowseSourcePresetState {
    fun stage(state: State, preset: FilterPreset, filters: FilterList): State {
        val previous = state.pendingPreset
        // Null is a saved toolbar state, not permission to use a later preset's text.
        val previousToolbarQuery = if (previous != null) previous.previousToolbarQuery else state.toolbarQuery
        val dropsQuery = preset.searchQuery == null && ownsQuery(state)
        return state.copy(
            pendingFilters = filters,
            toolbarQuery = preset.searchQuery ?: previousToolbarQuery.takeUnless { dropsQuery },
            pendingPreset = PendingPreset(
                presetId = preset.id,
                query = preset.searchQuery,
                previousToolbarQuery = previousToolbarQuery,
                previousFilters = previous?.previousFilters ?: state.pendingFilters,
                dropsQuery = dropsQuery,
            ),
            dialog = Dialog.Filter,
        )
    }

    fun reset(state: State, filters: FilterList): State {
        val previous = state.pendingPreset
        val previousToolbarQuery = if (previous != null) previous.previousToolbarQuery else state.toolbarQuery
        return state.copy(
            pendingFilters = filters,
            toolbarQuery = previousToolbarQuery.takeUnless { ownsQuery(state) },
            pendingPreset = if (ownsQuery(state)) {
                PendingPreset(
                    query = null,
                    previousToolbarQuery = previousToolbarQuery,
                    previousFilters = previous?.previousFilters ?: state.pendingFilters,
                    dropsQuery = true,
                )
            } else {
                null
            },
        )
    }

    fun apply(state: State, presetId: Long? = null): State {
        val pending = state.pendingPreset
        // Null preserves the current query; an empty string explicitly clears it.
        val query = pending?.query ?: "".takeIf { pending?.dropsQuery == true }
        val owner = if (pending != null) pending.query else state.appliedPresetQuery
        val unchangedPresetId = (state.listing as? Listing.Search)?.filterPresetId.takeIf {
            pending == null && state.pendingFilters.map(::filterState) == state.filters.map(::filterState)
        }
        return commitSearch(
            state,
            query,
            state.pendingFilters,
            presetId ?: pending?.presetId ?: unchangedPresetId,
            state.filters,
            owner,
        )
            .copy(dialog = null)
    }

    private fun filterState(filter: Any?): Any? = when (filter) {
        is Filter.Group<*> -> filter.state.map(::filterState)
        is Filter.Sort -> filter.state?.let { it.index to it.ascending }
        is Filter<*> -> filter.state
        else -> null
    }

    fun applyPreset(state: State, preset: FilterPreset, filters: FilterList): State =
        apply(stage(state, preset, filters), preset.id)

    fun search(
        state: State,
        query: String?,
        filters: FilterList?,
        presetId: Long? = null,
        defaultFilters: FilterList = state.filters,
    ): State = commitSearch(
        state,
        query,
        filters,
        presetId,
        defaultFilters,
        // Explicit submission transfers ownership even if the user submits identical text.
        state.appliedPresetQuery.takeIf { query == null },
    )

    private fun commitSearch(
        state: State,
        query: String?,
        filters: FilterList?,
        presetId: Long?,
        defaultFilters: FilterList,
        appliedPresetQuery: String?,
    ): State {
        val input = state.listing as? Listing.Search ?: Listing.Search(null, defaultFilters)
        val newQuery = query ?: input.query
        val newFilters = filters ?: input.filters
        return state.copy(
            listing = input.copy(
                query = newQuery,
                filters = newFilters,
                filterPresetId = presetId ?: input.filterPresetId.takeIf { filters == null },
            ),
            filters = newFilters,
            pendingFilters = newFilters,
            toolbarQuery = newQuery,
            pendingPreset = null,
            appliedPresetQuery = appliedPresetQuery,
        )
    }

    fun listingChanged(state: State, listing: Listing): State = state.copy(
        listing = listing,
        toolbarQuery = null,
        appliedPresetQuery = null,
        pendingPreset = null,
    )

    fun dismiss(state: State): State {
        val pending = state.pendingPreset ?: return state.copy(dialog = null)
        return state.copy(
            dialog = null,
            toolbarQuery = pending.previousToolbarQuery,
            pendingFilters = pending.previousFilters,
            pendingPreset = null,
        )
    }

    fun pendingQuery(state: State): String? = when {
        state.pendingPreset?.dropsQuery == true -> null
        else -> state.pendingPreset?.query ?: (state.listing as? Listing.Search)?.query
    }

    private fun ownsQuery(state: State): Boolean =
        state.appliedPresetQuery != null && (state.listing as? Listing.Search)?.query == state.appliedPresetQuery
}
