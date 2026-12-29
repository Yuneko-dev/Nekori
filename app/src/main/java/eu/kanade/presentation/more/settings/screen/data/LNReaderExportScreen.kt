package eu.kanade.presentation.more.settings.screen.data

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.widget.InfoWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.backup.create.LNReaderBackupExporter
import eu.kanade.tachiyomi.data.backup.create.LNReaderExportJob
import eu.kanade.tachiyomi.data.backup.create.LNReaderExportOptions
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.LazyColumnWithAction
import tachiyomi.presentation.core.components.SectionCard
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

class LNReaderExportScreen : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        var options by rememberSaveable(stateSaver = optionsSaver) { mutableStateOf(LNReaderExportOptions()) }

        val chooseFile = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("application/zip"),
        ) { uri ->
            if (uri != null) {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                LNReaderExportJob.start(context, uri, options)
                context.toast(TDMR.strings.lnreader_export_started)
                navigator.pop()
            }
        }

        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(TDMR.strings.lnreader_export_title),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { contentPadding ->
            LazyColumnWithAction(
                contentPadding = contentPadding,
                actionLabel = stringResource(TDMR.strings.lnreader_export_action),
                onClickAction = {
                    if (LNReaderExportJob.isRunning(context)) {
                        context.toast(MR.strings.backup_in_progress)
                    } else {
                        try {
                            chooseFile.launch(LNReaderBackupExporter.getFilename())
                        } catch (_: ActivityNotFoundException) {
                            context.toast(MR.strings.file_picker_error)
                        }
                    }
                },
            ) {
                item {
                    SectionCard(MR.strings.label_library) {
                        LNReaderExportOptions.entries.forEach { entry ->
                            LabeledCheckbox(
                                label = stringResource(entry.label),
                                checked = entry.getter(options),
                                onCheckedChange = { options = entry.setter(options, it) },
                            )
                        }
                    }
                }
                item {
                    InfoWidget(stringResource(TDMR.strings.lnreader_export_info))
                }
            }
        }
    }

    private companion object {
        val optionsSaver = listSaver<LNReaderExportOptions, Boolean>(
            save = { it.asBooleanArray().toList() },
            restore = { LNReaderExportOptions.fromBooleanArray(it.toBooleanArray()) },
        )
    }
}
