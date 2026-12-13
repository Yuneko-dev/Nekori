package mihon.presentation.source

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.widget.PrefsHorizontalPadding
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.more.settings.widget.plainPreferenceTextFieldColors
import eu.kanade.presentation.reader.settings.ReaderSwitchItem
import kotlinx.collections.immutable.PersistentList
import mihon.source.model.PluginInputKind
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputSchemaKind
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginNumberDraft
import mihon.source.model.PluginPendingText
import mihon.source.model.PluginRangeControl
import tachiyomi.core.common.preference.TriState
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.BaseSliderItem
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.CollapsibleBox
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.components.SelectItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.components.TextItem
import tachiyomi.presentation.core.components.TriStateItem
import tachiyomi.presentation.core.i18n.stringResource

internal data class PluginInputSuggestions(val query: String, val options: PersistentList<PluginInputOption>)

private val inlineErrorKinds = setOf(
    PluginInputKind.TEXT,
    PluginInputKind.PASSWORD,
    PluginInputKind.NUMBER,
)

internal fun PluginInputKind.isFilterGroup(schema: PluginInputSchemaKind): Boolean =
    schema == PluginInputSchemaKind.FILTER && (this == PluginInputKind.CHECKBOX || this == PluginInputKind.XCHECKBOX)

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
    uncommittedText: PluginPendingText? = null,
    onUncommittedTextChange: (PluginPendingText?) -> Unit = {},
    enabled: Boolean = true,
) {
    val inFilter = schema == PluginInputSchemaKind.FILTER
    // A settings dialog already provides its title and horizontal content padding.
    val inset = if (inFilter) SettingsItemsPaddings.Horizontal else 0.dp
    val title = field.label.takeIf { inFilter }
    Column {
        when (field.type) {
            PluginInputKind.TEXT, PluginInputKind.PASSWORD -> {
                val text = (value as PluginInputValue.StringValue).value
                if (inFilter && field.type == PluginInputKind.TEXT && field.autocomplete != true) {
                    TextItem(field.label, text) { onChange(PluginInputValue.StringValue(it)) }
                } else {
                    val password = field.type == PluginInputKind.PASSWORD
                    PluginSuggestionTextField(
                        text = text,
                        label = title,
                        onTextChange = { onChange(PluginInputValue.StringValue(it)) },
                        suggestions = suggestions.takeIf { field.autocomplete == true },
                        onSuggestionQuery = onSuggestionQuery.takeIf { field.autocomplete == true },
                        onSelect = { onChange(PluginInputValue.StringValue(it.value)) },
                        enabled = enabled,
                        modifier = Modifier.padding(horizontal = inset, vertical = 4.dp),
                        visualTransformation = if (password) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (password) KeyboardType.Password else KeyboardType.Text,
                        ),
                        error = error,
                    )
                }
            }
            PluginInputKind.MULTITEXT -> PluginMultiTextField(
                field, value as PluginInputValue.StringList, onChange, resetKey,
                suggestions, onSuggestionQuery, enabled,
                title, Modifier.padding(horizontal = inset, vertical = 4.dp), uncommittedText, onUncommittedTextChange,
            )
            PluginInputKind.NUMBER -> PluginNumberField(
                field, value as PluginInputValue.NumberValue, onChange, resetKey, error, enabled, title,
                Modifier.padding(horizontal = inset, vertical = 4.dp), uncommittedText, onUncommittedTextChange,
            )
            PluginInputKind.RANGE -> PluginRangeField(
                field = field,
                value = value as PluginInputValue.NumberValue,
                onChange = onChange,
                enabled = enabled,
                title = title.orEmpty(),
                modifier = Modifier.padding(horizontal = inset, vertical = SettingsItemsPaddings.Vertical),
            )
            PluginInputKind.DATETIME, PluginInputKind.COLOR -> {
                val current = (value as PluginInputValue.StringValue).value
                var open by rememberSaveable(field.key, resetKey) { mutableStateOf(false) }
                val color = field.type == PluginInputKind.COLOR
                TextPreferenceWidget(
                    title = field.label,
                    subtitle = if (color) current else pluginDateTimeLabel(current),
                    modifier = Modifier.padding(horizontal = SettingsItemsPaddings.Horizontal - PrefsHorizontalPadding),
                    onPreferenceClick = { open = true },
                )
                if (open) {
                    val confirm: (String) -> Unit = {
                        onChange(PluginInputValue.StringValue(it))
                        open = false
                    }
                    if (color) {
                        PluginColorDialog(field.label, current, onDismiss = { open = false }, onConfirm = confirm)
                    } else {
                        PluginDateTimeDialog(field.label, current, onDismiss = { open = false }, onConfirm = confirm)
                    }
                }
            }
            PluginInputKind.SWITCH -> ReaderSwitchItem(
                label = field.label,
                checked = (value as PluginInputValue.BooleanValue).value,
                onCheckedChange = { onChange(PluginInputValue.BooleanValue(it)) },
            )
            PluginInputKind.PICKER -> {
                val options = requireNotNull(field.options)
                SelectItem(
                    label = field.label,
                    options = remember(options) { options.map { it.label }.toTypedArray() },
                    selectedIndex = options.indexOfFirst { it.value == (value as PluginInputValue.StringValue).value },
                ) { onChange(PluginInputValue.StringValue(options[it].value)) }
            }
            PluginInputKind.RADIO, PluginInputKind.CHECKBOX, PluginInputKind.XCHECKBOX -> {
                if (field.type.isFilterGroup(schema)) {
                    CollapsibleBox(heading = field.label) {
                        Column { PluginOptionFields(field, value, onChange, inFilter, enabled) }
                    }
                } else {
                    if (inFilter) HeadingItem(field.label)
                    PluginOptionFields(field, value, onChange, inFilter, enabled)
                }
            }
        }
        if (error != null && field.type !in inlineErrorKinds) {
            Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = inset))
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
    enabled: Boolean,
    title: String?,
    modifier: Modifier,
    uncommittedText: PluginPendingText?,
    onUncommittedTextChange: (PluginPendingText?) -> Unit,
) {
    var text by rememberSaveable(field.key, resetKey) {
        mutableStateOf(uncommittedText?.text ?: value.value.toString())
    }
    val locale = LocalConfiguration.current.locales[0]
    fun updateText(raw: String) {
        text = raw
        val candidate = PluginNumberDraft(raw).candidate(field, locale)
        onUncommittedTextChange(if (candidate == null) PluginPendingText(raw) else null)
        candidate?.let(onChange)
    }
    val valid = PluginNumberDraft(text).candidate(field, locale) != null
    val hint = remember(field) {
        buildList {
            if (field.min != null || field.max != null) add("[${field.min ?: "−∞"}, ${field.max ?: "∞"}]")
            field.step?.let { add("Δ $it") }
        }.joinToString(" · ").takeIf(String::isNotEmpty)
    }
    val help = when {
        error != null -> error
        valid -> hint
        else -> stringResource(TDMR.strings.plugin_input_invalid_number) + hint?.let { " $it" }.orEmpty()
    }
    if (title == null) {
        TextField(
            value = text,
            onValueChange = ::updateText,
            enabled = enabled,
            isError = !valid || error != null,
            supportingText = help?.takeIf { !valid || error != null }?.let { { Text(it) } },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
            colors = plainPreferenceTextFieldColors(),
            modifier = modifier.fillMaxWidth(),
        )
        return
    }
    OutlinedTextField(
        value = text,
        onValueChange = ::updateText,
        label = { Text(title) },
        enabled = enabled,
        isError = !valid || error != null,
        supportingText = help?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        singleLine = true,
        modifier = modifier.fillMaxWidth(),
    )
}

/** The same native preference slider for a staged filter and an inline setting. Range never requests the IME. */
@Composable
internal fun PluginRangeField(
    field: PluginInputNode.Field,
    value: PluginInputValue.NumberValue,
    onChange: (PluginInputValue.NumberValue) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    title: String = field.label,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val range = remember(field) { PluginRangeControl.from(field) }
    val reason = if (range == null && !PluginRangeControl.isFixed(field)) {
        stringResource(TDMR.strings.plugin_input_range_unavailable)
    } else {
        null
    }
    BaseSliderItem(
        value = range?.index(value.value) ?: 0,
        valueRange = range?.track ?: IntRange.EMPTY,
        title = title,
        valueString = value.value.toString().removeSuffix(".0"),
        subtitle = reason,
        steps = range?.marks ?: 0,
        modifier = modifier,
        titleStyle = MaterialTheme.typography.bodyMedium,
        enabled = enabled && range != null,
        onChange = { index ->
            range?.valueAtIndex(index)?.let { candidate ->
                if (PluginNumberDraft(candidate.value.toString()).candidate(field) != null) onChange(candidate)
            }
        },
        onValueChangeFinished = onValueChangeFinished,
    )
}

@Composable
private fun PluginOptionFields(
    field: PluginInputNode.Field,
    value: PluginInputValue,
    onChange: (PluginInputValue) -> Unit,
    inFilter: Boolean,
    enabled: Boolean,
) {
    val options = requireNotNull(field.options)
    var search by rememberSaveable(field.key) { mutableStateOf("") }
    if (options.size > 15) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = { Text(stringResource(MR.strings.action_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(
                horizontal = if (inFilter) SettingsItemsPaddings.Horizontal else 0.dp,
                vertical = 4.dp,
            ),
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
                is PluginInputValue.StringValue -> RadioItem(option.label, selected) {
                    onChange(PluginInputValue.StringValue(option.value))
                }
                is PluginInputValue.StringList -> {
                    val toggle = {
                        onChange(
                            PluginInputValue.StringList(
                                if (selected) value.value.remove(option.value) else value.value.add(option.value),
                            ),
                        )
                    }
                    if (inFilter) {
                        CheckboxItem(option.label, selected, toggle)
                    } else {
                        LabeledCheckbox(option.label, selected, { toggle() }, enabled = enabled)
                    }
                }
                is PluginInputValue.Exclusions -> {
                    val state = when (option.value) {
                        in value.include -> TriState.ENABLED_IS
                        in value.exclude -> TriState.ENABLED_NOT
                        else -> TriState.DISABLED
                    }
                    val toggle: (TriState) -> Unit = { next ->
                        val include = value.include.remove(option.value)
                        val exclude = value.exclude.remove(option.value)
                        onChange(
                            PluginInputValue.Exclusions(
                                if (next == TriState.ENABLED_IS) include.add(option.value) else include,
                                if (next == TriState.ENABLED_NOT) exclude.add(option.value) else exclude,
                            ),
                        )
                    }
                    if (inFilter) {
                        TriStateItem(option.label, state, enabled = enabled, onClick = toggle)
                    } else {
                        LabeledCheckbox(option.label, state, toggle, enabled = enabled)
                    }
                }
                else -> Unit
            }
        }
    }
}
