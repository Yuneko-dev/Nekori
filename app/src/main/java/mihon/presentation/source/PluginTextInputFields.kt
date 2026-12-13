package mihon.presentation.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputValue
import mihon.source.model.addPluginSuggestionValue
import mihon.source.model.addPluginTextValues
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun PluginMultiTextField(
    field: PluginInputNode.Field,
    value: PluginInputValue.StringList,
    onChange: (PluginInputValue) -> Unit,
    resetKey: Any?,
    suggestions: PluginInputSuggestions?,
    onSuggestionQuery: (String) -> Unit,
    enabled: Boolean,
) {
    var draft by remember(field.key, resetKey) { mutableStateOf("") }
    fun commit(text: String) {
        val next = addPluginTextValues(value.value, text)
        if (next != value.value) onChange(PluginInputValue.StringList(next))
        draft = ""
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            value.value.forEachIndexed { index, item ->
                key(index, item) {
                    InputChip(
                        selected = false,
                        onClick = {
                            draft = item
                            onChange(PluginInputValue.StringList(value.value.removeAt(index)))
                        },
                        enabled = enabled,
                        label = { Text(item) },
                        trailingIcon = {
                            IconButton(
                                onClick = { onChange(PluginInputValue.StringList(value.value.removeAt(index))) },
                                enabled = enabled,
                            ) {
                                Icon(Icons.Default.Close, stringResource(MR.strings.action_remove))
                            }
                        },
                    )
                }
            }
        }
        PluginSuggestionTextField(
            text = draft,
            label = field.label,
            onTextChange = { if ('\n' in it) commit(it) else draft = it },
            suggestions = suggestions.takeIf { field.autocomplete == true },
            onSuggestionQuery = if (field.autocomplete == true) onSuggestionQuery else ({}),
            onSelect = {
                onChange(PluginInputValue.StringList(addPluginSuggestionValue(value.value, it.value)))
                draft = ""
            },
            enabled = enabled,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commit(draft) }),
            trailingIcon = {
                IconButton(onClick = { commit(draft) }, enabled = enabled && draft.isNotBlank()) {
                    Icon(Icons.Default.Add, stringResource(MR.strings.action_add))
                }
            },
        )
    }
}

/** The popup cannot take input focus; response query association prevents displaying a stale query. */
@Composable
internal fun PluginSuggestionTextField(
    text: String,
    label: String,
    onTextChange: (String) -> Unit,
    suggestions: PluginInputSuggestions?,
    onSuggestionQuery: (String) -> Unit,
    onSelect: (PluginInputOption) -> Unit,
    enabled: Boolean,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    error: String? = null,
    placeholder: String? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    var focused by remember { mutableStateOf(false) }
    var suppressed by remember { mutableStateOf(false) }
    var width by remember { mutableStateOf(0.dp) }
    val density = LocalDensity.current
    Column {
        OutlinedTextField(
            value = text,
            onValueChange = {
                suppressed = false
                onTextChange(it)
                onSuggestionQuery(it.trim())
            },
            label = { Text(label) },
            placeholder = placeholder?.let { { Text(it) } },
            trailingIcon = trailingIcon,
            enabled = enabled,
            singleLine = true,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            isError = error != null,
            supportingText = error?.let { { Text(it) } },
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { width = with(density) { it.width.toDp() } }
                .onFocusChanged {
                    focused = it.isFocused
                    if (focused) {
                        suppressed = false
                        onSuggestionQuery(text.trim())
                    }
                },
        )
        Box {
            if (enabled && focused && !suppressed && suggestions != null && suggestions.query == text.trim()) {
                val options = suggestions.options.take(6)
                if (options.isNotEmpty()) {
                    Popup(
                        properties = PopupProperties(focusable = false),
                        onDismissRequest = { suppressed = true },
                    ) {
                        Surface(
                            modifier = Modifier.width(width),
                            shape = MaterialTheme.shapes.small,
                            shadowElevation = 4.dp,
                        ) {
                            Column {
                                options.forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option.label) },
                                        onClick = {
                                            suppressed = true
                                            onSelect(option)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
