package eu.kanade.tachiyomi.ui.browse.migration.search

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.animateFloatingActionButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel
import eu.kanade.tachiyomi.ui.browse.source.browse.FilterPresetsDialog
import eu.kanade.tachiyomi.ui.browse.source.browse.PluginFilterDialog
import eu.kanade.tachiyomi.ui.browse.source.browse.SourceFilterDialog
import kotlinx.coroutines.flow.MutableStateFlow
import mihon.presentation.source.PluginInputSuggestions
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun MigrateSourceSearchFilterButton(
    viewModel: BrowseSourceViewModel,
    state: BrowseSourceViewModel.State,
    hasPresets: Boolean,
) {
    val filtersLoading = state.pluginFiltersLoading
    val retryFilters = state.pluginFilterError
    val hasFilters = state.pluginBrowse?.inputs?.definitions?.isNotEmpty() == true ||
        state.filters.isNotEmpty() ||
        (viewModel.foregroundSource is JsSource && state.pluginInputsReady && hasPresets)
    val enabled = !filtersLoading && !state.pluginLoadError
    val filterLabel = stringResource(MR.strings.action_filter)
    val label = if (retryFilters) "$filterLabel: ${stringResource(MR.strings.action_retry)}" else filterLabel
    SmallExtendedFloatingActionButton(
        text = { Text(label) },
        icon = {
            if (filtersLoading) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    if (retryFilters) Icons.Outlined.Refresh else Icons.Outlined.FilterList,
                    contentDescription = null,
                )
            }
        },
        onClick = {
            if (enabled) {
                if (retryFilters) {
                    viewModel.reloadPluginInputs(retryFilters = true)
                } else {
                    viewModel.openFilterSheet()
                }
            }
        },
        modifier = Modifier
            .animateFloatingActionButton(
                visible = filtersLoading || retryFilters || hasFilters,
                alignment = Alignment.BottomEnd,
            )
            .semantics { if (!enabled) disabled() },
    )
}

@Composable
internal fun MigrateSourceSearchFilterDialogs(
    viewModel: BrowseSourceViewModel,
    state: BrowseSourceViewModel.State,
    filterPresets: List<FilterPreset>,
) {
    val emptySuggestions = remember { MutableStateFlow(emptyMap<String, PluginInputSuggestions>()) }
    val pluginSuggestions by (viewModel.pluginSuggestions?.state ?: emptySuggestions).collectAsState()
    when (state.dialog) {
        is BrowseSourceViewModel.Dialog.Filter -> {
            if (viewModel.foregroundSource is JsSource) {
                state.pluginBrowse?.let { plugin ->
                    PluginFilterDialog(
                        state = plugin,
                        suggestions = pluginSuggestions,
                        uncommittedText = state.pluginUncommittedText,
                        canSubmit = state.pluginInputsReady && state.pluginUncommittedText.isEmpty(),
                        error = state.pluginFormError,
                        onDismiss = viewModel::dismissFilterDialog,
                        onReset = {
                            viewModel.resetFilters()
                            !viewModel.state.value.pluginFormError
                        },
                        onApply = viewModel::applyFilters,
                        onChange = viewModel::updatePluginDraft,
                        onUncommittedTextChange = viewModel::setPluginUncommittedText,
                        onSuggestionQuery = viewModel::queryPluginSuggestions,
                        onOpenPresets = viewModel::openPresetSheet,
                        findDuplicatePreset = viewModel::findDuplicateFilterPreset,
                        onSavePreset = viewModel::saveFilterPreset,
                    )
                }
            } else {
                SourceFilterDialog(
                    onDismissRequest = viewModel::dismissFilterDialog,
                    filters = state.pendingFilters,
                    onReset = viewModel::resetFilters,
                    onFilter = viewModel::applyFilters,
                    onUpdate = viewModel::setFilters,
                    onOpenPresets = viewModel::openPresetSheet,
                    currentSearchQuery = state.pendingQuery,
                    findDuplicatePreset = viewModel::findDuplicateFilterPreset,
                    onSavePreset = viewModel::saveFilterPreset,
                    onFetchFilterSuggestions = viewModel::fetchFilterSuggestions,
                )
            }
        }
        is BrowseSourceViewModel.Dialog.FilterPresets -> {
            FilterPresetsDialog(
                onDismissRequest = viewModel::closePresetSheet,
                presets = filterPresets,
                onLoadPreset = viewModel::loadFilterPreset,
                onDeletePreset = viewModel::deleteFilterPreset,
                onSetDefaultPreset = viewModel::setDefaultFilterPreset,
                onSetFavoritePreset = viewModel::setFavoriteFilterPreset,
                onMovePreset = viewModel::moveFilterPreset,
            )
        }
        else -> Unit
    }
}
