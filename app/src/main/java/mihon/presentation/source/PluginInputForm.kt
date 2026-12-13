package mihon.presentation.source

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList
import mihon.source.model.CanonicalPluginInputs
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginInputValues
import mihon.source.model.PluginNumberDraft
import mihon.source.model.PluginRangeControl
import tachiyomi.core.common.preference.TriState
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.CollapsibleBox
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.components.TriStateItem
import tachiyomi.presentation.core.components.material.DISABLED_ALPHA
import tachiyomi.presentation.core.i18n.stringResource

/** Query/result association is explicit. The future caller owns source/schema/context caching and pacing. */
internal data class PluginInputSuggestions(val query: String, val options: PersistentList<PluginInputOption>)

/**
 * Pure native form presentation. Values, errors, lifetime enablement and submissions belong to the caller.
 * No settings store, network operation, persistence inference or API validation is performed here.
 */
@Composable
internal fun PluginInputForm(
    inputs: CanonicalPluginInputs,
    values: PluginInputValues,
    onValueChange: (String, PluginInputValue) -> Unit,
    modifier: Modifier = Modifier,
    resetKey: Any? = Unit,
    errors: Map<String, String> = emptyMap(),
    suggestions: Map<String, PluginInputSuggestions> = emptyMap(),
    onSuggestionQuery: (String, String) -> Unit = { _, _ -> },
    onDraftValidityChange: (String, Boolean) -> Unit = { _, _ -> },
    enabled: Boolean = true,
) {
    Column(modifier) {
        PluginInputNodes(
            inputs.definitions, values, onValueChange, resetKey, errors, suggestions,
            onSuggestionQuery, onDraftValidityChange, enabled,
        )
    }
}

@Composable
private fun PluginInputNodes(
    definitions: List<PluginInputNode>,
    values: PluginInputValues,
    onValueChange: (String, PluginInputValue) -> Unit,
    resetKey: Any?,
    errors: Map<String, String>,
    suggestions: Map<String, PluginInputSuggestions>,
    onSuggestionQuery: (String, String) -> Unit,
    onDraftValidityChange: (String, Boolean) -> Unit,
    enabled: Boolean,
) {
    definitions.forEachIndexed { index, node ->
        key(resetKey, if (node is PluginInputNode.Field) node.key else index) {
            when (node) {
                is PluginInputNode.Group -> {
                    HeadingItem(node.label)
                    Column(Modifier.padding(start = 12.dp)) {
                        PluginInputNodes(
                            node.children, values, onValueChange, resetKey, errors, suggestions,
                            onSuggestionQuery, onDraftValidityChange, enabled,
                        )
                    }
                }
                PluginInputNode.Separator -> HorizontalDivider(Modifier.padding(vertical = 8.dp))
                is PluginInputNode.Field -> PluginInputField(
                    field = node,
                    schema = PluginInputSchemaKind.FILTER,
                    value = values.getValue(node.key),
                    onChange = { onValueChange(node.key, it) },
                    resetKey = resetKey,
                    error = errors[node.key],
                    suggestions = suggestions[node.key],
                    onSuggestionQuery = { onSuggestionQuery(node.key, it) },
                    onDraftValidityChange = { onDraftValidityChange(node.key, it) },
                    enabled = enabled,
                )
            }
        }
    }
}

internal fun PluginInputKind.isFilterGroup(schema: PluginInputSchemaKind): Boolean =
    schema == PluginInputSchemaKind.FILTER && (this == PluginInputKind.CHECKBOX || this == PluginInputKind.XCHECKBOX)

/** Settings already open the field in its own dialog; only the filter sheet needs a disclosure. */
@Composable
internal fun PluginInputField(
    field: PluginInputNode.Field,
    schema: PluginInputSchemaKind,
    value: PluginInputValue,
    onChange: (PluginInputValue) -> Unit,
    resetKey: Any? = Unit,
    error: String? = null,
    suggestions: PluginInputSuggestions? = null,
    onSuggestionQuery: (String) -> Unit = {},
    onDraftValidityChange: (Boolean) -> Unit = {},
    enabled: Boolean = true,
) {
    Column {
        when (field.type) {
            PluginInputKind.TEXT, PluginInputKind.PASSWORD, PluginInputKind.DATETIME, PluginInputKind.COLOR -> {
                val text = (value as PluginInputValue.StringValue).value
                PluginStringField(field, text, onChange, error, suggestions, onSuggestionQuery, enabled)
            }
            PluginInputKind.MULTITEXT -> PluginMultiTextField(
                field,
                value as PluginInputValue.StringList,
                onChange,
                resetKey,
                suggestions,
                onSuggestionQuery,
                enabled,
            )
            PluginInputKind.NUMBER, PluginInputKind.RANGE -> PluginNumberField(
                field,
                value as PluginInputValue.NumberValue,
                onChange,
                resetKey,
                error,
                onDraftValidityChange,
                enabled,
            )
            PluginInputKind.SWITCH -> Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(field.label, Modifier.weight(1f))
                Switch(
                    checked = (value as PluginInputValue.BooleanValue).value,
                    onCheckedChange = { onChange(PluginInputValue.BooleanValue(it)) },
                    enabled = enabled,
                )
            }
            PluginInputKind.PICKER -> {
                PluginPickerField(field, value as PluginInputValue.StringValue, onChange, enabled)
            }
            PluginInputKind.RADIO, PluginInputKind.CHECKBOX, PluginInputKind.XCHECKBOX -> {
                val change = onChange.takeIf { enabled }
                if (field.type.isFilterGroup(schema)) {
                    CollapsibleBox(heading = field.label) {
                        Column { PluginOptionFields(field, value, change) }
                    }
                } else {
                    HeadingItem(field.label)
                    PluginOptionFields(field, value, change)
                }
            }
        }
        if (error != null && field.type !in textFieldKinds && field.type !in numericKinds) {
            Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 24.dp))
        }
    }
}

@Composable
private fun PluginStringField(
    field: PluginInputNode.Field,
    text: String,
    onChange: (PluginInputValue) -> Unit,
    error: String?,
    suggestions: PluginInputSuggestions?,
    onSuggestionQuery: (String) -> Unit,
    enabled: Boolean,
) {
    val password = field.type == PluginInputKind.PASSWORD
    val autocomplete = field.type == PluginInputKind.TEXT && field.autocomplete == true
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
        PluginSuggestionTextField(
            text = text,
            label = field.label,
            onTextChange = { onChange(PluginInputValue.StringValue(it)) },
            suggestions = suggestions.takeIf { autocomplete },
            onSuggestionQuery = if (autocomplete) onSuggestionQuery else ({}),
            onSelect = { onChange(PluginInputValue.StringValue(it.value)) },
            enabled = enabled,
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
            ),
            error = error,
            placeholder = when (field.type) {
                PluginInputKind.DATETIME -> "YYYY-MM-DDTHH:mm:ss.SSSZ"
                PluginInputKind.COLOR -> "#RRGGBB"
                else -> null
            },
        )
        if (field.type == PluginInputKind.COLOR) {
            previewColor(text)?.let { color ->
                Box(Modifier.fillMaxWidth().height(24.dp).padding(top = 4.dp).background(color))
            }
        }
    }
}

@Composable
private fun PluginNumberField(
    field: PluginInputNode.Field,
    value: PluginInputValue.NumberValue,
    onChange: (PluginInputValue) -> Unit,
    resetKey: Any?,
    error: String?,
    onDraftValidityChange: (Boolean) -> Unit,
    enabled: Boolean,
) {
    var draft by remember(field.key, resetKey) { mutableStateOf(PluginNumberDraft(value.value.toString())) }
    // Parent echoes must not destroy "-", "1.", an exponent draft, or the user's decimal precision.
    LaunchedEffect(value, resetKey) {
        if (draft.candidate() != value) draft = PluginNumberDraft(value.value.toString())
    }
    val valid = draft.candidate() != null
    val latestValidityChange by rememberUpdatedState(onDraftValidityChange)
    LaunchedEffect(valid, resetKey) { latestValidityChange(valid) }
    DisposableEffect(field.key, resetKey) { onDispose { latestValidityChange(true) } }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
        OutlinedTextField(
            value = draft.text,
            onValueChange = {
                draft = PluginNumberDraft(it)
                val candidate = draft.candidate()
                latestValidityChange(candidate != null)
                candidate?.let(onChange)
            },
            label = { Text(field.label) },
            enabled = enabled,
            isError = !valid || error != null,
            supportingText = {
                when {
                    error != null -> Text(error)
                    !valid -> Text(stringResource(MR.strings.chapter_error))
                    else -> Text(
                        buildList {
                            if (field.min != null || field.max != null) {
                                add("[${field.min ?: "−∞"}, ${field.max ?: "∞"}]")
                            }
                            field.step?.let { add("Δ $it") }
                        }.joinToString(" · "),
                    )
                }
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val range = remember(field) { PluginRangeControl.from(field) }
        if (range != null) {
            Slider(
                value = range.position(value.value),
                onValueChange = {
                    val candidate = range.candidate(it)
                    draft = PluginNumberDraft(candidate.value.toString())
                    latestValidityChange(true)
                    onChange(candidate)
                },
                enabled = enabled,
            )
        }
    }
}

@Composable
private fun PluginPickerField(
    field: PluginInputNode.Field,
    value: PluginInputValue.StringValue,
    onChange: (PluginInputValue) -> Unit,
    enabled: Boolean,
) {
    val options = requireNotNull(field.options)
    var expanded by remember(field.key) { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { if (enabled) expanded = it }) {
        OutlinedTextField(
            value = options.firstOrNull { it.value == value.value }?.label.orEmpty(),
            onValueChange = {},
            label = { Text(field.label) },
            readOnly = true,
            enabled = enabled,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 4.dp),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        expanded = false
                        onChange(PluginInputValue.StringValue(option.value))
                    },
                )
            }
        }
    }
}

@Composable
private fun PluginOptionFields(
    field: PluginInputNode.Field,
    value: PluginInputValue,
    onChange: ((PluginInputValue) -> Unit)?,
) {
    val options = requireNotNull(field.options)
    var search by remember(field.key) { mutableStateOf("") }
    if (options.size > 15) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            label = { Text(stringResource(MR.strings.action_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        )
    }
    val needle = search.trim()
    options.forEach { option ->
        val selected = when (value) {
            is PluginInputValue.StringValue -> value.value == option.value
            is PluginInputValue.StringList -> option.value in value.value
            is PluginInputValue.Exclusions -> option.value in value.include || option.value in value.exclude
            else -> false
        }
        if (needle.isNotEmpty() && !selected && !option.label.contains(needle, ignoreCase = true)) return@forEach
        key(option.value) {
            when (value) {
                is PluginInputValue.StringValue -> if (onChange == null) {
                    PluginDisabledOption(option.label) { RadioButton(selected, onClick = null, enabled = false) }
                } else {
                    RadioItem(option.label, selected) { onChange(PluginInputValue.StringValue(option.value)) }
                }
                is PluginInputValue.StringList -> if (onChange == null) {
                    PluginDisabledOption(option.label) { Checkbox(selected, onCheckedChange = null, enabled = false) }
                } else {
                    CheckboxItem(option.label, selected) {
                        onChange(
                            PluginInputValue.StringList(
                                if (selected) {
                                    value.value.filterNot { it == option.value }.toPersistentList()
                                } else {
                                    value.value.add(option.value)
                                },
                            ),
                        )
                    }
                }
                is PluginInputValue.Exclusions -> {
                    val state = when (option.value) {
                        in value.include -> TriState.ENABLED_IS
                        in value.exclude -> TriState.ENABLED_NOT
                        else -> TriState.DISABLED
                    }
                    TriStateItem(option.label, state, enabled = onChange != null) { next ->
                        onChange?.invoke(
                            PluginInputValue.Exclusions(
                                (
                                    value.include.filterNot { it == option.value } +
                                        listOfNotNull(
                                            option.value.takeIf {
                                                next == TriState.ENABLED_IS
                                            },
                                        )
                                    ).toPersistentList(),
                                (
                                    value.exclude.filterNot { it == option.value } +
                                        listOfNotNull(
                                            option.value.takeIf {
                                                next == TriState.ENABLED_NOT
                                            },
                                        )
                                    ).toPersistentList(),
                            ),
                        )
                    }
                }
                else -> Unit
            }
        }
    }
}

/** Preview only; invalid color/date/bounds candidates are still the shared API's responsibility. */
private fun previewColor(value: String): Color? = value.takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }
    ?.drop(1)?.toLongOrNull(16)?.let { Color((0xFF000000L or it).toInt()) }

private val textFieldKinds = setOf(
    PluginInputKind.TEXT,
    PluginInputKind.PASSWORD,
    PluginInputKind.DATETIME,
    PluginInputKind.COLOR,
)
private val numericKinds = setOf(PluginInputKind.NUMBER, PluginInputKind.RANGE)

@Composable
private fun PluginDisabledOption(label: String, control: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        control()
        Text(label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA))
    }
}
