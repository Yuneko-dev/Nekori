package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import eu.kanade.domain.source.model.FilterPreset
import eu.kanade.presentation.components.AdaptiveSheet
import mihon.presentation.source.PluginInputField
import mihon.presentation.source.PluginInputSuggestions
import mihon.source.model.PluginBrowseState
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginPendingText
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun PluginFilterDialog(
    state: PluginBrowseState,
    suggestions: Map<String, PluginInputSuggestions>,
    uncommittedText: Map<String, PluginPendingText>,
    canSubmit: Boolean,
    error: Boolean,
    onDismiss: () -> Unit,
    onReset: () -> Boolean,
    onApply: () -> Unit,
    onChange: (String, PluginInputValue) -> Unit,
    onUncommittedTextChange: (String, PluginPendingText?) -> Unit,
    onSuggestionQuery: (String, String) -> Unit,
    onOpenPresets: () -> Unit,
    findDuplicatePreset: (name: String, setAsDefault: Boolean, includeSearchText: Boolean) -> FilterPreset?,
    onSavePreset: (name: String, setAsDefault: Boolean, includeSearchText: Boolean, favorite: Boolean) -> Unit,
) {
    if (state.inputs.values.isEmpty()) {
        AdaptiveSheet(onDismissRequest = onDismiss) {
            TextButton(onClick = onOpenPresets, modifier = Modifier.padding(SettingsItemsPaddings.Horizontal)) {
                Text(stringResource(TDMR.strings.browse_filter_presets_title))
            }
        }
        return
    }
    val rows = remember(state.inputs.definitions) { pluginFilterRows(state.inputs.definitions) }
    SourceFilterSheet(
        onDismiss = onDismiss,
        onReset = onReset,
        onApply = onApply,
        onOpenPresets = onOpenPresets,
        findDuplicatePreset = findDuplicatePreset,
        onSavePreset = onSavePreset,
        currentQuery = state.pendingQuery,
        canSubmit = canSubmit,
    ) { reset ->
        if (error) {
            item {
                Text(
                    stringResource(TDMR.strings.plugin_filter_edit_failed),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(SettingsItemsPaddings.Horizontal),
                )
            }
        }
        itemsIndexed(
            rows,
            key = { index, node ->
                if (node is PluginInputNode.Field) "$reset:field:${node.key}" else "$reset:layout:$index"
            },
        ) { _, node ->
            when (node) {
                is PluginInputNode.Group -> HeadingItem(node.label)
                PluginInputNode.Separator -> HorizontalDivider()
                is PluginInputNode.Field -> PluginInputField(
                    field = node,
                    schema = PluginInputSchemaKind.FILTER,
                    value = state.draftValues.getValue(node.key),
                    onChange = { onChange(node.key, it) },
                    resetKey = reset,
                    suggestions = suggestions[node.key],
                    onSuggestionQuery = { onSuggestionQuery(node.key, it) },
                    uncommittedText = uncommittedText[node.key],
                    onUncommittedTextChange = { onUncommittedTextChange(node.key, it) },
                )
            }
        }
    }
}

/** Layout groups are section headings, not nested margins or extra field values. */
internal fun pluginFilterRows(nodes: List<PluginInputNode>): List<PluginInputNode> = buildList {
    fun append(rows: List<PluginInputNode>) {
        for (row in rows) {
            add(row)
            if (row is PluginInputNode.Group) append(row.children)
        }
    }
    append(nodes)
}
