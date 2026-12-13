package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AdaptiveSheet
import mihon.presentation.source.PluginInputForm
import mihon.presentation.source.PluginInputSuggestions
import mihon.source.model.PluginBrowseState
import mihon.source.model.PluginInputValue
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.Button
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun PluginFilterDialog(
    state: PluginBrowseState,
    suggestions: Map<String, PluginInputSuggestions>,
    canSubmit: Boolean,
    error: Boolean,
    onDismiss: () -> Unit,
    onReset: () -> Boolean,
    onApply: () -> Unit,
    onChange: (String, PluginInputValue) -> Unit,
    onDraftValidity: (String, Boolean) -> Unit,
    onSuggestionQuery: (String, String) -> Unit,
    onOpenPresets: () -> Unit,
    onSavePreset: (String, Boolean, Boolean) -> Unit,
) {
    if (state.inputs.values.isEmpty()) {
        AdaptiveSheet(onDismissRequest = onDismiss) {
            TextButton(onClick = onOpenPresets, modifier = Modifier.padding(16.dp)) {
                Text(stringResource(TDMR.strings.browse_filter_presets_title))
            }
        }
        return
    }
    var reset by remember { mutableIntStateOf(0) }
    var save by remember { mutableStateOf(false) }
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.85f
    AdaptiveSheet(onDismissRequest = onDismiss) {
        Column(Modifier.heightIn(max = maxHeight)) {
            Row(Modifier.padding(8.dp)) {
                TextButton(onClick = {
                    if (onReset()) reset++
                }) { Text(stringResource(MR.strings.action_reset)) }
                IconButton(onClick = { save = true }, enabled = canSubmit) {
                    Icon(Icons.Default.Save, stringResource(TDMR.strings.browse_filter_save_preset_cd))
                }
                IconButton(onClick = onOpenPresets) {
                    Icon(Icons.Outlined.BookmarkBorder, stringResource(TDMR.strings.browse_filter_presets_cd))
                }
                Spacer(Modifier.weight(1f))
                Button(onClick = onApply, enabled = canSubmit) { Text(stringResource(MR.strings.action_filter)) }
            }
            HorizontalDivider()
            if (error) {
                Text(
                    stringResource(MR.strings.chapter_error),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                key(reset, state.inputs.definitions) {
                    PluginInputForm(
                        inputs = state.inputs,
                        values = state.draftValues,
                        onValueChange = onChange,
                        resetKey = reset,
                        suggestions = suggestions,
                        onSuggestionQuery = onSuggestionQuery,
                        onDraftValidityChange = onDraftValidity,
                    )
                }
            }
        }
    }
    if (save) {
        SavePresetDialog(
            hasSearchText = !state.pendingQuery.isNullOrBlank(),
            onDismiss = { save = false },
            onSave = { name, default, query ->
                onSavePreset(name, default, query)
                save = false
            },
        )
    }
}
