package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.core.util.ifSourcesLoaded
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.advanced.DomainForwardingDialog
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import mihon.app.di.appGraph
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen

class SourcePreferencesScreen(val sourceId: Long, val sessionId: String? = null) : Screen() {

    @Composable
    override fun Content() {
        if (!ifSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val appGraph = LocalContext.current.appGraph
        val source = appGraph.sourceManager.getOrStub(sourceId)
        val navigator = LocalNavigator.currentOrThrow
        var domainForwardingSource by rememberSaveable { mutableStateOf<String?>(null) }

        domainForwardingSource?.let { origin ->
            DomainForwardingDialog(
                manager = appGraph.networkHelper.domainForwarding,
                initialSource = origin,
                lockSource = true,
                onDismissRequest = { domainForwardingSource = null },
            )
        }

        Scaffold(
            topBar = {
                AppBar(
                    title = source.getNameForMangaInfo(appGraph.sourcePreferences),
                    navigateUp = navigator::pop,
                    scrollBehavior = it,
                )
            },
        ) { contentPadding ->
            if (source !is JsSource) {
                EmptyScreen(
                    message = stringResource(MR.strings.source_not_installed, source.name),
                    modifier = Modifier.padding(contentPadding),
                )
                return@Scaffold
            }

            val model = assistedMetroViewModel<PluginSettingsViewModel, PluginSettingsViewModel.Factory> {
                create(source, sessionId)
            }
            PluginSettingsContent(sourceId, model, contentPadding) { domainForwardingSource = it }
        }
    }
}
