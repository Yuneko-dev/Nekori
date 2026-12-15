package mihon.source.model

import androidx.compose.runtime.Immutable

/** Only native drafts/submitted requests. Settings resolution and workflow ownership remain in the host. */
@Immutable
data class PluginBrowseState(
    val homepage: PluginHomepage,
    val inputs: CanonicalPluginInputs,
    val request: SubmittedPluginListing?,
    val rememberedAction: PluginHomepageAction?,
    val draftValues: PluginInputValues,
    val toolbarQuery: String? = null,
    val presetId: Long? = null,
    val appliedPresetQuery: String? = null,
    val pending: Pending? = null,
    val filtersNeedReview: Boolean = false,
) {
    @Immutable
    data class Pending(
        val presetId: Long?,
        val query: String?,
        val dropsQuery: Boolean,
        val previousToolbarQuery: String?,
        val previousValues: PluginInputValues,
    )

    val appliedValues: PluginInputValues get() = request?.filters?.takeUnless { filtersNeedReview } ?: inputs.values
    val committedQuery: String? get() = (request as? SubmittedPluginListing.Search)?.query?.takeIf { it.isNotBlank() }
    val pendingQuery: String? get() = when {
        pending?.dropsQuery == true -> null
        else -> pending?.query ?: committedQuery
    }

    fun openFilters(): PluginBrowseState = copy(draftValues = appliedValues, pending = null)

    fun select(action: PluginHomepageAction): PluginBrowseState {
        if (homepage.entries.none { it.action == action }) return this
        return copy(
            request = SubmittedPluginListing.Homepage(action),
            filtersNeedReview = false,
            draftValues = inputs.values,
            rememberedAction = action,
            toolbarQuery = null,
            presetId = null,
            appliedPresetQuery = null,
            pending = null,
        )
    }

    fun search(query: String?): PluginBrowseState {
        if (filtersNeedReview && query == null) return this
        val submitted = query ?: committedQuery
        return copy(
            request = listing(submitted, request?.filters?.takeUnless { filtersNeedReview }),
            filtersNeedReview = false,
            presetId = presetId.takeUnless { filtersNeedReview },
            toolbarQuery = submitted,
            appliedPresetQuery = appliedPresetQuery.takeIf { query == null },
            pending = null,
        )
    }

    fun stage(id: Long, query: String?, values: PluginInputValues): PluginBrowseState {
        val previousToolbar = if (pending != null) pending.previousToolbarQuery else toolbarQuery
        val dropsQuery = query == null && ownsQuery()
        return copy(
            draftValues = values,
            toolbarQuery = query ?: previousToolbar.takeUnless { dropsQuery },
            pending = Pending(id, query, dropsQuery, previousToolbar, pending?.previousValues ?: draftValues),
        )
    }

    fun reset(values: PluginInputValues): PluginBrowseState {
        val previousToolbar = if (pending != null) pending.previousToolbarQuery else toolbarQuery
        return copy(
            draftValues = values,
            toolbarQuery = previousToolbar.takeUnless { ownsQuery() },
            pending = if (ownsQuery()) {
                Pending(null, null, true, previousToolbar, pending?.previousValues ?: draftValues)
            } else {
                null
            },
        )
    }

    fun apply(): PluginBrowseState {
        val query = when {
            pending?.dropsQuery == true -> null
            pending?.query != null -> pending.query
            else -> committedQuery
        }
        val nextPresetId = if (pending == null && !filtersNeedReview && draftValues == appliedValues) {
            presetId
        } else {
            pending?.presetId
        }
        return copy(
            request = listing(query, draftValues),
            filtersNeedReview = false,
            toolbarQuery = query,
            presetId = nextPresetId,
            appliedPresetQuery = if (pending != null) pending.query else appliedPresetQuery,
            pending = null,
        )
    }

    fun dismiss(): PluginBrowseState = pending?.let {
        copy(draftValues = it.previousValues, toolbarQuery = it.previousToolbarQuery, pending = null)
    } ?: this

    private fun listing(query: String?, values: PluginInputValues?): SubmittedPluginListing? =
        when {
            !query.isNullOrBlank() -> SubmittedPluginListing.Search(query, values)
            !values.isNullOrEmpty() -> SubmittedPluginListing.Search("", values)
            else -> homepage.initialAction(rememberedAction)?.let { SubmittedPluginListing.Homepage(it) }
        }

    private fun ownsQuery(): Boolean = appliedPresetQuery != null && committedQuery == appliedPresetQuery

    companion object {
        fun initial(
            homepage: PluginHomepage,
            inputs: CanonicalPluginInputs,
            query: String?,
            preferredAction: PluginHomepageAction? = null,
        ): PluginBrowseState {
            val action = homepage.initialAction(preferredAction)
            val request = if (!query.isNullOrBlank()) {
                SubmittedPluginListing.Search(query)
            } else {
                action?.let { SubmittedPluginListing.Homepage(it) }
            }
            return PluginBrowseState(homepage, inputs, request, action, inputs.values, query)
        }
    }
}
