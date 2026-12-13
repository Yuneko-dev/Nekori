package mihon.presentation.source

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.widget.plainPreferenceTextFieldColors
import eu.kanade.tachiyomi.ui.browse.source.browse.FilterSuggestionPopup
import eu.kanade.tachiyomi.ui.browse.source.browse.SourceMultiTextChip
import mihon.source.model.PluginInputNode
import mihon.source.model.PluginInputOption
import mihon.source.model.PluginInputValue
import mihon.source.model.PluginPendingText
import mihon.source.model.commitPluginToken
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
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
    title: String?,
    modifier: Modifier,
    uncommittedText: PluginPendingText?,
    onUncommittedTextChange: (PluginPendingText?) -> Unit,
) {
    var draft by rememberSaveable(field.key, resetKey) { mutableStateOf(uncommittedText?.text.orEmpty()) }
    var editing by rememberSaveable(field.key, resetKey) { mutableStateOf(uncommittedText?.tokenIndex) }
    fun updateDraft(text: String, index: Int? = editing) {
        draft = text
        editing = index
        onUncommittedTextChange(PluginPendingText(text, index).takeIf { index != null || text.isNotBlank() })
    }
    fun commit(text: String, suggestion: Boolean = false) {
        val next = commitPluginToken(value.value, editing, text, suggestion)
        if (next != value.value) onChange(PluginInputValue.StringList(next))
        updateDraft("", null)
    }
    Column(modifier) {
        if (value.value.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(bottom = 4.dp),
            ) {
                value.value.forEachIndexed { index, item ->
                    key(index, item) {
                        SourceMultiTextChip(
                            label = item,
                            selected = editing == index,
                            editEnabled = editing == index || (editing == null && draft.isBlank()),
                            onEdit = { if (editing == index) updateDraft("", null) else updateDraft(item, index) },
                            onRemove = {
                                if (editing == index) {
                                    updateDraft("", null)
                                } else {
                                    editing?.takeIf { it > index }?.let { updateDraft(draft, it - 1) }
                                }
                                onChange(PluginInputValue.StringList(value.value.removeAt(index)))
                            },
                            enabled = enabled,
                        )
                    }
                }
            }
        }
        PluginSuggestionTextField(
            text = draft,
            label = title,
            onTextChange = { if (editing == null && '\n' in it) commit(it) else updateDraft(it) },
            suggestions = suggestions.takeIf { field.autocomplete == true },
            onSuggestionQuery = onSuggestionQuery.takeIf { field.autocomplete == true },
            onSelect = { commit(it.value, suggestion = true) },
            enabled = enabled,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commit(draft) }),
            hint = when {
                editing != null -> stringResource(TDMR.strings.plugin_input_edit_token)
                draft.isNotBlank() -> stringResource(TDMR.strings.plugin_input_add_token)
                else -> null
            },
            trailingIcon = {
                IconButton(onClick = { commit(draft) }, enabled = enabled && (editing != null || draft.isNotBlank())) {
                    Icon(Icons.Default.Add, stringResource(MR.strings.action_add))
                }
            },
        )
    }
}

/** Keep focus in the editor and reuse the filter sheet's keyboard-aware suggestions popup. */
@Composable
internal fun PluginSuggestionTextField(
    text: String,
    label: String?,
    onTextChange: (String) -> Unit,
    suggestions: PluginInputSuggestions?,
    onSuggestionQuery: ((String) -> Unit)?,
    onSelect: (PluginInputOption) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    error: String? = null,
    hint: String? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    var focused by remember { mutableStateOf(false) }
    var suppressed by remember { mutableStateOf(false) }
    var anchor by remember { mutableStateOf<Rect?>(null) }
    val edit: (String) -> Unit = {
        suppressed = false
        onTextChange(it)
        onSuggestionQuery?.invoke(it.trim())
    }
    val input = Modifier
        .fillMaxWidth()
        .onGloballyPositioned { anchor = it.boundsInWindow() }
        .onFocusChanged {
            focused = it.isFocused
            if (focused) {
                suppressed = false
                onSuggestionQuery?.invoke(text.trim())
            }
        }
    val help: @Composable (() -> Unit)? = (error ?: hint)?.let { { Text(it) } }
    Column(modifier) {
        if (label == null) {
            // The Settings tag dialog already provides its own inset. Align the caret with its title and chips.
            val interaction = remember { MutableInteractionSource() }
            val colors = plainPreferenceTextFieldColors()
            BasicTextField(
                value = text,
                onValueChange = edit,
                modifier = input,
                enabled = enabled,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = if (enabled) colors.unfocusedTextColor else colors.disabledTextColor,
                ),
                cursorBrush = SolidColor(colors.cursorColor),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                visualTransformation = visualTransformation,
                interactionSource = interaction,
                decorationBox = { innerTextField ->
                    TextFieldDefaults.DecorationBox(
                        value = text,
                        innerTextField = innerTextField,
                        enabled = enabled,
                        singleLine = true,
                        visualTransformation = visualTransformation,
                        interactionSource = interaction,
                        trailingIcon = trailingIcon,
                        supportingText = help,
                        isError = error != null,
                        colors = colors,
                        contentPadding = TextFieldDefaults.contentPaddingWithoutLabel(
                            start = 0.dp,
                            top = 8.dp,
                            bottom = 8.dp,
                        ),
                    )
                },
            )
        } else {
            OutlinedTextField(
                value = text,
                onValueChange = edit,
                modifier = input,
                enabled = enabled,
                singleLine = true,
                label = { Text(label) },
                trailingIcon = trailingIcon,
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                visualTransformation = visualTransformation,
                supportingText = help,
                isError = error != null,
            )
        }
        FilterSuggestionPopup(
            visible = enabled && focused && !suppressed && suggestions?.query == text.trim(),
            suggestions = suggestions?.options.orEmpty(),
            label = { it.label },
            onSelect = {
                suppressed = true
                onSelect(it)
            },
            onDismiss = { suppressed = true },
            anchorBounds = anchor,
        )
    }
}
