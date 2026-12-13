package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import mihon.presentation.source.PluginInputField
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.inputFields
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
internal fun PluginSettingsContent(
    sourceId: Long,
    model: PluginSettingsViewModel,
    padding: PaddingValues,
    onForwarding: (String) -> Unit,
) {
    val state by model.state.collectAsState()
    val suggestions by model.suggestions.collectAsState()
    val preferences = remember { Injekt.get<LibraryPreferences>() }
    val reversed by preferences.reversedChapterSources.changes().collectAsState(
        preferences.reversedChapterSources.get(),
    )
    LazyColumn(contentPadding = padding) {
        item {
            SwitchPreferenceWidget(
                title = stringResource(TDMR.strings.source_pref_reverse_chapter_list_title),
                subtitle = stringResource(TDMR.strings.source_pref_reverse_chapter_list_summary),
                checked = sourceId.toString() in reversed,
                onCheckedChanged = {
                    val current = preferences.reversedChapterSources.get()
                    preferences.reversedChapterSources.set(
                        if (it) {
                            current + sourceId.toString()
                        } else {
                            current -
                                sourceId.toString()
                        },
                    )
                },
            )
            TextPreferenceWidget(
                title = stringResource(TDMR.strings.domain_forwarding_title),
                subtitle = stringResource(TDMR.strings.domain_forwarding_plugin_summary),
                onPreferenceClick = state.baseUrl?.let { { onForwarding(it) } },
            )
        }
        when {
            state.loading -> item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(stringResource(MR.strings.loading))
                }
            }
            state.loadError -> item {
                EmptyScreen(
                    MR.strings.chapter_error,
                    modifier = Modifier.height(240.dp),
                    actions = listOf(EmptyScreenAction(MR.strings.action_retry, Icons.Outlined.Refresh, model::reload)),
                )
            }
            else -> item {
                if (state.savedRefreshFailed) {
                    Text(
                        "${stringResource(
                            MR.strings.action_save,
                        )} ✓ · ${stringResource(MR.strings.action_webview_refresh)}: " +
                            stringResource(MR.strings.chapter_error),
                        modifier = Modifier.padding(24.dp),
                    )
                    TextButton(onClick = model::reload) { Text(stringResource(MR.strings.action_retry)) }
                }
                state.inputs?.let { inputs ->
                    PluginSettingsRows(inputs.definitions, inputs.values, model::edit)
                }
            }
        }
    }
    val draft = state.draft
    val field = state.inputs?.definitions?.inputFields()?.firstOrNull { it.key == draft?.key }
    if (draft != null && field != null) {
        val maxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.65f
        AlertDialog(
            onDismissRequest = model::dismiss,
            title = { Text(field.label) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
                    PluginInputField(
                        field, PluginInputSchemaKind.SETTING, draft.value, model::change,
                        resetKey = field.key,
                        error = stringResource(MR.strings.chapter_error).takeIf { draft.error },
                        suggestions = suggestions[field.key], onSuggestionQuery = model::suggest,
                        onDraftValidityChange = model::valid, enabled = !state.saving,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = model::save, enabled = draft.valid && !state.saving) {
                    if (state.saving) {
                        CircularProgressIndicator(Modifier.padding(end = 8.dp).size(18.dp), strokeWidth = 2.dp)
                    }
                    Text(stringResource(MR.strings.action_save))
                }
            },
            dismissButton = {
                TextButton(onClick = model::dismiss, enabled = !state.saving) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun PluginSettingsRows(
    nodes: List<PluginInputNode>,
    values: mihon.source.model.PluginInputValues,
    onEdit: (PluginInputNode.Field) -> Unit,
) {
    nodes.forEach { node ->
        when (node) {
            is PluginInputNode.Group -> {
                HeadingItem(node.label)
                Column(Modifier.padding(start = 12.dp)) { PluginSettingsRows(node.children, values, onEdit) }
            }
            PluginInputNode.Separator -> HorizontalDivider()
            is PluginInputNode.Field -> {
                val value = values.getValue(node.key)
                val summary = if (node.type == PluginInputKind.PASSWORD) {
                    "••••••"
                } else {
                    when (value) {
                        is PluginInputValue.StringValue -> node.options?.firstOrNull { it.value == value.value }?.label
                            ?: value.value
                        is PluginInputValue.BooleanValue -> if (value.value) "✓" else "—"
                        is PluginInputValue.NumberValue -> value.value.toString()
                        is PluginInputValue.StringList -> value.value.joinToString { selected ->
                            node.options?.firstOrNull { it.value == selected }?.label ?: selected
                        }
                        is PluginInputValue.Exclusions -> listOf(
                            value.include.joinToString {
                                "+ ${node.options?.firstOrNull { option -> option.value == it }?.label ?: it}"
                            },
                            value.exclude.joinToString {
                                "− ${node.options?.firstOrNull { option -> option.value == it }?.label ?: it}"
                            },
                        ).filter { it.isNotEmpty() }.joinToString(" · ")
                    }
                }
                TextPreferenceWidget(title = node.label, subtitle = summary, onPreferenceClick = { onEdit(node) })
            }
        }
    }
}
