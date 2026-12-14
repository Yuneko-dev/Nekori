package eu.kanade.tachiyomi.ui.browse.extension.details

import android.text.InputType
import android.widget.ArrayAdapter
import android.widget.EditText
import androidx.appcompat.widget.ListPopupWindow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import eu.kanade.tachiyomi.widget.TachiyomiTextInputEditText
import mihon.presentation.source.PluginInputSuggestions
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun PluginTextPreferenceDialog(
    title: String,
    value: String,
    isPassword: Boolean = false,
    enabled: Boolean = true,
    canConfirm: Boolean = true,
    error: String? = null,
    suggestions: PluginInputSuggestions? = null,
    onQuery: ((String) -> Unit)? = null,
    onChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val change by rememberUpdatedState(onChange)
    val query by rememberUpdatedState(onQuery)
    AlertDialog(
        onDismissRequest = { if (enabled) onDismiss() },
        title = { Text(title) },
        text = {
            key(title, isPassword) {
                var editor by remember { mutableStateOf<EditText?>(null) }
                var selectedQuery by remember { mutableStateOf<String?>(null) }
                // Keep the incognito-aware IME and leave draft persistence to the plugin workflow.
                AndroidView(
                    modifier = Modifier.fillMaxWidth(),
                    factory = { context ->
                        TachiyomiTextInputEditText(context).apply {
                            isSaveEnabled = false
                            setSingleLine()
                            if (isPassword) {
                                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            }
                            setText(value)
                            setSelection(length())
                            doAfterTextChanged {
                                val raw = it?.toString().orEmpty()
                                change(raw)
                                if (raw.trim() != selectedQuery) {
                                    selectedQuery = null
                                    query?.invoke(raw.trim())
                                }
                            }
                            doOnAttach { view ->
                                view.requestFocus()
                                SoftwareKeyboardControllerCompat(view).show()
                            }
                            doOnLayout { editor = this }
                        }
                    },
                    update = { edit ->
                        edit.isEnabled = enabled
                        if (edit.error?.toString() != error) edit.error = error
                    },
                )
                val edit = editor
                if (edit != null && onQuery != null) {
                    LaunchedEffect(edit) { query?.invoke(value.trim()) }
                    val typed = value.trim()
                    if (enabled && selectedQuery != typed && suggestions?.query == typed) {
                        PluginTextSuggestions(edit, suggestions) { picked ->
                            selectedQuery = picked.trim()
                            edit.setText(picked)
                            edit.setSelection(edit.length())
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = enabled && canConfirm) {
                Text(stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = enabled) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun PluginTextSuggestions(
    edit: EditText,
    suggestions: PluginInputSuggestions,
    onSelect: (String) -> Unit,
) {
    if (suggestions.options.isEmpty()) return
    val select by rememberUpdatedState(onSelect)
    DisposableEffect(edit, suggestions) {
        val options = suggestions.options.take(6)
        val popup = ListPopupWindow(edit.context)
        popup.anchorView = edit
        popup.setAdapter(
            ArrayAdapter(
                edit.context,
                android.R.layout.simple_dropdown_item_1line,
                options.map { it.label },
            ),
        )
        popup.setOnItemClickListener { _, _, position, _ ->
            if (edit.text.toString().trim() == suggestions.query) {
                select(options[position].value)
            }
            popup.dismiss()
        }
        popup.show()
        onDispose { popup.dismiss() }
    }
}
