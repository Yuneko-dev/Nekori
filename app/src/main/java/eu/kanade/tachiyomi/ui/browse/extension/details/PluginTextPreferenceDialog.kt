package eu.kanade.tachiyomi.ui.browse.extension.details

import android.content.DialogInterface
import android.os.Bundle
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.widget.ArrayAdapter
import android.widget.EditText
import androidx.activity.compose.LocalActivity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.widget.ListPopupWindow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.core.os.bundleOf
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.preference.DialogPreference
import androidx.preference.EditTextPreference
import androidx.preference.EditTextPreferenceDialogFragmentCompat
import androidx.preference.Preference
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.widget.TachiyomiTextInputEditText.Companion.setIncognito
import mihon.presentation.source.PluginInputSuggestions

private const val EDITOR_KEY = "plugin-text"

/** AndroidX looks up the preference on its target fragment, just as on the old SourcePreferencesFragment. */
internal class PluginTextPreferenceTarget : Fragment(), DialogPreference.TargetFragment {
    var label = ""
    var bind: ((EditText) -> Unit)? = null
    var shown: ((AlertDialog) -> Unit)? = null
    var cancelled: (() -> Unit)? = null

    private val preference by lazy(LazyThreadSafetyMode.NONE) {
        val context = requireContext()
        val overlay = TypedValue().also { context.theme.resolveAttribute(R.attr.preferenceTheme, it, true) }
        EditTextPreference(ContextThemeWrapper(context, overlay.resourceId)).apply {
            isPersistent = false
            key = EDITOR_KEY
            title = label
            dialogTitle = label
            // The fragment saves preference.text in its bundle. Supply the live draft only on binding.
            text = ""
            setOnBindEditTextListener { edit ->
                edit.isSaveEnabled = false
                edit.setIncognito(lifecycleScope)
                bind?.invoke(edit)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Preference> findPreference(key: CharSequence): T? =
        if (key == EDITOR_KEY) preference as T else null

    @Suppress("DEPRECATION")
    override fun onStart() {
        super.onStart()
        if (bind != null) return
        // A process-restored pair has no live plugin workflow. The owning screen reopens a retained draft.
        val fm = parentFragmentManager
        val transaction = fm.beginTransaction()
        fm.fragments.filterIsInstance<PluginTextEditorFragment>().filter { it.targetFragment === this }
            .forEach { transaction.remove(it) }
        transaction.remove(this).commitAllowingStateLoss()
    }
}

/** Creation, inflation, binding, dialog theme, focus and IME are all the stock AndroidX implementation. */
@Suppress("DEPRECATION")
internal class PluginTextEditorFragment : EditTextPreferenceDialogFragmentCompat() {
    private val owner get() = targetFragment as PluginTextPreferenceTarget

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (owner.bind == null) showsDialog = false
    }

    override fun onStart() {
        super.onStart()
        (dialog as? AlertDialog)?.let { owner.shown?.invoke(it) }
    }

    override fun onCancel(dialog: DialogInterface) {
        owner.cancelled?.invoke()
        super.onCancel(dialog)
    }

    companion object {
        fun create(target: PluginTextPreferenceTarget) = PluginTextEditorFragment().apply {
            arguments = bundleOf(ARG_KEY to EDITOR_KEY)
            setTargetFragment(target, 0)
        }
    }
}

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
    val activity = LocalActivity.current as FragmentActivity
    val target = remember(activity, title, isPassword) { PluginTextPreferenceTarget().also { it.label = title } }
    val fragment = remember(target) { PluginTextEditorFragment.create(target) }
    var editor by remember(target) { mutableStateOf<EditText?>(null) }
    var alert by remember(target) { mutableStateOf<AlertDialog?>(null) }
    var selectedQuery by remember(target) { mutableStateOf<String?>(null) }
    val currentValue by rememberUpdatedState(value)
    val change by rememberUpdatedState(onChange)
    val confirm by rememberUpdatedState(onConfirm)
    val dismiss by rememberUpdatedState(onDismiss)
    val query by rememberUpdatedState(onQuery)

    DisposableEffect(fragment) {
        var watcher: TextWatcher? = null
        target.bind = { edit ->
            if (isPassword) edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            edit.setText(currentValue)
            edit.setSelection(edit.length())
            editor = edit
            watcher = edit.doAfterTextChanged {
                val raw = it?.toString().orEmpty()
                change(raw)
                if (raw.trim() != selectedQuery) {
                    selectedQuery = null
                    query?.invoke(raw.trim())
                }
            }
        }
        target.shown = { dialog ->
            // Keep the same editor open if the V3 write fails; do not let AndroidX persist the choice.
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { confirm() }
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener { dismiss() }
            alert = dialog
            query?.invoke(currentValue.trim())
        }
        target.cancelled = { dismiss() }
        val fm = activity.supportFragmentManager
        var enqueued = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !enqueued && !fm.isStateSaved && !fm.isDestroyed) {
                fragment.show(fm.beginTransaction().add(target, null), null)
                enqueued = true
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            watcher?.let { editor?.removeTextChangedListener(it) }
            target.bind = null
            target.shown = null
            target.cancelled = null
            if (enqueued && !fm.isDestroyed) {
                fm.beginTransaction().remove(fragment).remove(target).commitAllowingStateLoss()
            }
        }
    }

    SideEffect {
        fragment.isCancelable = enabled
        editor?.let { edit ->
            edit.isEnabled = enabled
            if (edit.error?.toString() != error) edit.error = error
        }
        alert?.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = enabled && canConfirm
        alert?.getButton(DialogInterface.BUTTON_NEGATIVE)?.isEnabled = enabled
    }

    val edit = editor ?: return
    val popup = remember(edit, onQuery != null) {
        onQuery?.let { ListPopupWindow(edit.context).apply { anchorView = edit } }
    } ?: return
    DisposableEffect(popup) { onDispose { popup.dismiss() } }
    LaunchedEffect(popup, alert, value, enabled, suggestions, selectedQuery) {
        val typed = value.trim()
        val options = suggestions?.takeIf { enabled && selectedQuery != typed && it.query == typed }?.options.orEmpty()
        if (options.isEmpty() || alert?.isShowing != true) {
            popup.dismiss()
        } else {
            val shown = options.take(6)
            popup.setAdapter(
                ArrayAdapter(
                    edit.context,
                    android.R.layout.simple_dropdown_item_1line,
                    shown.map {
                        it.label
                    },
                ),
            )
            popup.setOnItemClickListener { _, _, position, _ ->
                if (edit.text.toString().trim() == typed) {
                    val picked = shown[position].value
                    selectedQuery = picked.trim()
                    edit.setText(picked)
                    edit.setSelection(edit.length())
                }
                popup.dismiss()
            }
            popup.show()
        }
    }
}
