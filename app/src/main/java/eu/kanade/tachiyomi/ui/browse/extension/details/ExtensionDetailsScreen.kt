package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.browse.ExtensionDetailsScreen
import eu.kanade.presentation.browse.components.UninstallJsPluginDialog
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.ui.webview.WebViewScreen
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.flow.collectLatest
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen

data class ExtensionDetailsScreen(
    private val pkgName: String,
) : Screen() {

    @Composable
    override fun Content() {
        val viewModel = viewModel<ExtensionDetailsViewModel>(
            factory = ExtensionDetailsViewModel.Factory,
            extras = CreationExtras {
                set(ExtensionDetailsViewModel.PKG_NAME_KEY, pkgName)
            },
        )
        val state by viewModel.state.collectAsState()

        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val uninstallFailed = stringResource(TDMR.strings.plugin_uninstall_failed)
        LaunchedEffect(viewModel, navigator, uninstallFailed) {
            viewModel.events.collectLatest { event ->
                when (event) {
                    ExtensionDetailsEvent.Uninstalled -> navigator.pop()
                    ExtensionDetailsEvent.UninstallFailed -> context.toast(uninstallFailed)
                }
            }
        }

        if (state.isLoading) {
            LoadingScreen()
            return
        }

        val extension = state.extension
        var showUninstallDialog by remember(pkgName) { mutableStateOf(false) }

        ExtensionDetailsScreen(
            navigateUp = navigator::pop,
            state = state,
            onClickSourcePreferences = { navigator.push(SourcePreferencesScreen(it)) },
            onClickEnableAll = { viewModel.toggleSources(true) },
            onClickDisableAll = { viewModel.toggleSources(false) },
            onClickClearCookies = viewModel::clearCookies,
            onClickUninstall = {
                if (extension is Extension.JsPlugin) {
                    showUninstallDialog = true
                } else {
                    viewModel.uninstallExtension()
                }
            },
            onClickWebsite = { source ->
                navigator.push(
                    WebViewScreen(
                        url = source.baseUrl,
                        initialTitle = source.name,
                        sourceId = source.id,
                    ),
                )
            },
            onClickSource = viewModel::toggleSource,
            onClickIncognito = viewModel::toggleIncognito,
        )

        if (showUninstallDialog && extension is Extension.JsPlugin) {
            UninstallJsPluginDialog(
                plugin = extension,
                onDismissRequest = { showUninstallDialog = false },
                onConfirm = viewModel::uninstallExtension,
            )
        }
    }
}
