package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.widget.ListPreferenceWidget
import eu.kanade.presentation.more.settings.widget.LocalPreferenceWrapText
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.PrefsHorizontalPadding
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import mihon.app.di.appGraph
import mihon.presentation.source.PluginColorDialog
import mihon.presentation.source.PluginDateTimeDialog
import mihon.presentation.source.PluginInputField
import mihon.presentation.source.PluginRangeField
import mihon.presentation.source.pluginDateTimeLabel
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.inputFields
import mihon.source.model.pluginNumberText
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.EmptyScreenAction
import tachiyomi.presentation.core.screens.LoadingScreen

@Composable
internal fun PluginSettingsContent(
    sourceId: Long,
    model: PluginSettingsViewModel,
    padding: PaddingValues,
    onForwarding: (String) -> Unit,
) {
    val context = LocalContext.current
    val state by model.state.collectAsState()
    val preferences = remember(context) { context.appGraph.libraryPreferences }
    val sourcePreferences = remember(context) { context.appGraph.sourcePreferences }
    val reversed by preferences.reversedChapterSources.changes().collectAsState(
        preferences.reversedChapterSources.get(),
    )
    val hideCustomHomepageChipsPref = remember(sourcePreferences) {
        sourcePreferences.hideCustomHomepageChipsSources()
    }
    val hideCustomHomepageChips by hideCustomHomepageChipsPref.changes().collectAsState(
        hideCustomHomepageChipsPref.get(),
    )
    ScrollbarLazyColumn(contentPadding = padding) {
        item {
            SwitchPreferenceWidget(
                title = stringResource(TDMR.strings.source_pref_reverse_chapter_list_title),
                subtitle = stringResource(TDMR.strings.source_pref_reverse_chapter_list_summary),
                checked = sourceId.toString() in reversed,
                onCheckedChanged = { checked ->
                    val sources = preferences.reversedChapterSources.get()
                    preferences.reversedChapterSources.set(
                        if (checked) sources + sourceId.toString() else sources - sourceId.toString(),
                    )
                },
            )
        }
        item {
            TextPreferenceWidget(
                title = stringResource(TDMR.strings.domain_forwarding_title),
                subtitle = stringResource(TDMR.strings.domain_forwarding_plugin_summary),
                onPreferenceClick = state.baseUrl?.let { { onForwarding(it) } },
            )
        }
        item {
            SwitchPreferenceWidget(
                title = stringResource(TDMR.strings.source_pref_hide_custom_homepage_chips_title),
                subtitle = stringResource(TDMR.strings.source_pref_hide_custom_homepage_chips_summary),
                checked = sourceId.toString() in hideCustomHomepageChips,
                onCheckedChanged = { checked ->
                    val sources = hideCustomHomepageChipsPref.get()
                    hideCustomHomepageChipsPref.set(
                        if (checked) sources + sourceId.toString() else sources - sourceId.toString(),
                    )
                },
            )
        }
        when {
            state.loading && state.inputs == null -> item { LoadingScreen(Modifier.height(96.dp)) }
            state.loadError -> item {
                EmptyScreen(
                    MR.strings.chapter_error,
                    modifier = Modifier.height(240.dp),
                    actions = listOf(EmptyScreenAction(MR.strings.action_retry, Icons.Outlined.Refresh, model::reload)),
                )
            }
            else -> {
                // Keep the visible rows in place during a background settings refresh.
                if (state.savedRefreshFailed) {
                    item {
                        TextPreferenceWidget(
                            title = stringResource(TDMR.strings.plugin_setting_refresh_failed),
                            subtitle = stringResource(MR.strings.action_retry),
                            icon = Icons.Outlined.Refresh,
                            onPreferenceClick = if (state.loading) null else model::reload,
                        )
                    }
                }
                state.inputs?.let { pluginSettingsRows(it.definitions, state, model) }
            }
        }
    }

    val draft = state.draft ?: return
    val field = state.inputs?.definitions?.inputFields()?.firstOrNull { it.key == draft.key } ?: return
    val error = if (draft.error) stringResource(TDMR.strings.plugin_setting_save_failed) else null
    val canSave = draft.valid && !state.saving && state.inputs?.values?.get(draft.key) != draft.value
    val suggestions by model.suggestions.collectAsState()
    if (field.type == PluginInputKind.TEXT || field.type == PluginInputKind.PASSWORD) {
        PluginTextPreferenceDialog(
            title = field.label,
            value = (draft.value as PluginInputValue.StringValue).value,
            isPassword = field.type == PluginInputKind.PASSWORD,
            enabled = !state.saving,
            error = error,
            suggestions = suggestions[field.key],
            onQuery = if (field.type == PluginInputKind.TEXT && field.autocomplete == true) model::suggest else null,
            onChange = { model.change(PluginInputValue.StringValue(it)) },
            onConfirm = if (canSave) model::save else model::dismiss,
            onDismiss = model::dismiss,
        )
        return
    }

    AlertDialog(
        onDismissRequest = model::dismiss,
        title = { Text(field.label) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                PluginInputField(
                    field, PluginInputSchemaKind.SETTING, draft.value, model::change,
                    resetKey = field.key,
                    error = error,
                    suggestions = suggestions[field.key], onSuggestionQuery = model::suggest,
                    onUncommittedTextChange = { model.valid(it == null) }, enabled = !state.saving,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = model::save, enabled = canSave) {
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

private fun LazyListScope.pluginSettingsRows(
    nodes: List<PluginInputNode>,
    state: PluginSettingsViewModel.State,
    model: PluginSettingsViewModel,
) {
    if (state.inputs == null) return
    for (node in nodes) {
        when (node) {
            is PluginInputNode.Group -> {
                item { PreferenceGroupHeader(node.label) }
                pluginSettingsRows(node.children, state, model)
            }
            PluginInputNode.Separator -> item { HorizontalDivider() }
            is PluginInputNode.Field -> item(key = node.key) {
                CompositionLocalProvider(LocalPreferenceWrapText provides true) {
                    PluginSettingRow(node, state.displayed(node), state.canChoose, state.canEdit, model)
                }
                if (state.choiceErrorKey == node.key) {
                    Text(
                        stringResource(TDMR.strings.plugin_setting_save_failed),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = PrefsHorizontalPadding),
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginSettingRow(
    field: PluginInputNode.Field,
    value: PluginInputValue,
    enabled: Boolean,
    canOpenEditor: Boolean,
    model: PluginSettingsViewModel,
) {
    val restart = if (field.requiresRestart == true) stringResource(MR.strings.requires_app_restart) else null
    fun subtitle(value: String?): String? = when {
        restart == null -> value
        value.isNullOrBlank() -> restart
        else -> "$value\n$restart"
    }

    when (field.type) {
        PluginInputKind.SWITCH -> SwitchPreferenceWidget(
            title = field.label,
            subtitle = restart,
            checked = (value as PluginInputValue.BooleanValue).value,
            enabled = enabled,
            onCheckedChanged = { model.commitChoice(field, PluginInputValue.BooleanValue(it)) },
        )
        PluginInputKind.PICKER, PluginInputKind.RADIO -> {
            val selected = (value as PluginInputValue.StringValue).value
            val entries = remember(field.options) { field.options.orEmpty().associate { it.value to it.label } }
            ListPreferenceWidget(
                value = selected,
                title = field.label,
                subtitle = subtitle(entries[selected] ?: selected),
                icon = null,
                entries = entries,
                enabled = enabled && entries.isNotEmpty(),
                onValueChange = { model.commitChoice(field, PluginInputValue.StringValue(it)) },
            )
        }
        PluginInputKind.COLOR, PluginInputKind.DATETIME -> {
            val text = (value as PluginInputValue.StringValue).value
            var open by rememberSaveable(field.type) { mutableStateOf(false) }
            TextPreferenceWidget(
                title = field.label,
                subtitle = subtitle(if (field.type == PluginInputKind.DATETIME) pluginDateTimeLabel(text) else text),
                onPreferenceClick = if (enabled) ({ open = true }) else null,
            )
            if (open && enabled) {
                val dismiss = { open = false }
                val confirm = { picked: String ->
                    open = false
                    model.commitChoice(field, PluginInputValue.StringValue(picked))
                }
                if (field.type == PluginInputKind.COLOR) {
                    PluginColorDialog(field.label, text, onDismiss = dismiss, onConfirm = confirm)
                } else {
                    PluginDateTimeDialog(field.label, text, onDismiss = dismiss, onConfirm = confirm)
                }
            }
        }
        PluginInputKind.CHECKBOX, PluginInputKind.XCHECKBOX -> {
            PreferenceGroupHeader(field.label)
            Column(Modifier.padding(horizontal = PrefsHorizontalPadding)) {
                if (restart != null) Text(restart, style = MaterialTheme.typography.bodySmall)
                PluginInputField(
                    field = field,
                    schema = PluginInputSchemaKind.SETTING,
                    value = value,
                    onChange = { model.commitChoice(field, it) },
                    enabled = enabled,
                )
            }
        }
        PluginInputKind.RANGE -> {
            var dragging by remember(field) { mutableStateOf<PluginInputValue.NumberValue?>(null) }
            PluginRangeField(
                field = field,
                value = dragging ?: (value as PluginInputValue.NumberValue),
                subtitle = restart,
                enabled = enabled,
                modifier = Modifier.padding(horizontal = PrefsHorizontalPadding, vertical = 8.dp),
                onChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { model.commitChoice(field, it) }
                    dragging = null
                },
            )
        }
        else -> TextPreferenceWidget(
            title = field.label,
            subtitle = subtitle(field.settingSummary(value)),
            onPreferenceClick = if (canOpenEditor) ({ model.edit(field) }) else null,
        )
    }
}

internal fun PluginInputNode.Field.settingSummary(value: PluginInputValue): String? {
    fun label(selected: String) = options?.firstOrNull { it.value == selected }?.label ?: selected
    return when (value) {
        is PluginInputValue.BooleanValue -> null
        is PluginInputValue.StringValue -> if (type == PluginInputKind.PASSWORD) {
            "••••••".takeIf { value.value.isNotEmpty() }
        } else {
            value.value
        }
        is PluginInputValue.NumberValue -> value.value.pluginNumberText()
        is PluginInputValue.StringList -> value.value.joinToString(transform = ::label)
        is PluginInputValue.Exclusions -> listOf(
            value.include.joinToString { "+ ${label(it)}" },
            value.exclude.joinToString { "- ${label(it)}" },
        ).filter { it.isNotEmpty() }.joinToString(" · ")
    }
}
