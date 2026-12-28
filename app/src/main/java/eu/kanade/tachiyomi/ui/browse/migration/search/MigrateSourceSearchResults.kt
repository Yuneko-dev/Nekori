package eu.kanade.tachiyomi.ui.browse.migration.search

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen

@Composable
internal fun MigrateSourceSearchResults(
    viewModel: BrowseSourceViewModel,
    state: BrowseSourceViewModel.State,
    contentPadding: PaddingValues,
    content: @Composable () -> Unit,
) {
    val waitingForListing = state.pluginFiltersLoading && state.pluginBrowse?.request == null
    val isPlugin = viewModel.foregroundSource is JsSource
    if (isPlugin && (state.pluginLoading || waitingForListing)) {
        LoadingScreen(Modifier.padding(contentPadding))
    } else if (isPlugin && state.pluginBrowse?.filtersNeedReview == true &&
        !state.pluginLoadError && !state.pluginFilterError
    ) {
        EmptyScreen(
            message = stringResource(TDMR.strings.plugin_filters_changed),
            modifier = Modifier.padding(contentPadding),
            actions = listOf(
                EmptyScreenAction(MR.strings.action_filter_empty, Icons.Outlined.FilterList) {
                    viewModel.search(state.pluginBrowse?.committedQuery.orEmpty())
                },
            ),
        )
    } else if (isPlugin && (state.pluginLoadError || state.blockedByPluginFilters)) {
        EmptyScreen(
            message = stringResource(MR.strings.chapter_error),
            modifier = Modifier.padding(contentPadding),
            actions = listOf(
                EmptyScreenAction(MR.strings.action_retry, Icons.Outlined.Refresh) {
                    viewModel.reloadPluginInputs(retryFilters = state.pluginFilterError)
                },
            ),
        )
    } else if (isPlugin && state.pluginBrowse?.request == null) {
        EmptyScreen(MR.strings.no_results_found, Modifier.padding(contentPadding))
    } else {
        content()
    }
}
