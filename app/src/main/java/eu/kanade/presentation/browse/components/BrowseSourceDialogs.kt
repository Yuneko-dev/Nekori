package eu.kanade.presentation.browse.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import eu.kanade.tachiyomi.extension.model.Extension
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun RemoveMangaDialog(
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
    mangaToRemove: Manga,
) {
    RemovalConfirmationDialog(
        message = stringResource(MR.strings.remove_manga, mangaToRemove.title),
        confirmLabel = stringResource(MR.strings.action_remove),
        onDismissRequest = onDismissRequest,
        onConfirm = onConfirm,
    )
}

@Composable
internal fun UninstallJsPluginDialog(
    plugin: Extension.JsPlugin,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
) {
    RemovalConfirmationDialog(
        message = stringResource(MR.strings.remove_private_extension_message, plugin.name),
        confirmLabel = stringResource(MR.strings.ext_uninstall),
        onDismissRequest = onDismissRequest,
        onConfirm = onConfirm,
    )
}

@Composable
private fun RemovalConfirmationDialog(
    message: String,
    confirmLabel: String,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismissRequest()
                    onConfirm()
                },
            ) {
                Text(text = confirmLabel)
            }
        },
        title = {
            Text(text = stringResource(MR.strings.are_you_sure))
        },
        text = {
            Text(text = message)
        },
    )
}
