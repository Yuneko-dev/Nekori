package eu.kanade.tachiyomi.ui.browse.extension.details

import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import mihon.app.di.appGraph
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PluginTextPreferenceDialog(
    title: String,
    canConfirm: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    sourceId: Long? = null,
    saving: Boolean = false,
    confirmLabel: String = stringResource(MR.strings.action_ok),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val privacy = remember(context) { context.appGraph.getIncognitoState }
    val incognito by remember(privacy, sourceId) { privacy.subscribe(sourceId) }
        .collectAsState(remember(privacy, sourceId) { privacy.await(sourceId) })

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(title) },
        text = {
            // Compose fills EditorInfo when creating the connection. Add the privacy flag afterwards.
            InterceptPlatformTextInput(
                interceptor = { request, next ->
                    next.startInputMethod { info ->
                        request.createInputConnection(info).also {
                            if (incognito) {
                                info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                            }
                        }
                    }
                },
            ) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { content() }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !saving && canConfirm) {
                if (saving) {
                    CircularProgressIndicator(Modifier.padding(end = 8.dp).size(18.dp), strokeWidth = 2.dp)
                }
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}
