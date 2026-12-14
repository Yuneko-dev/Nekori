package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.core.util.ifSourcesLoaded
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.advanced.DomainForwardingDialog
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class SourcePreferencesScreen(val sourceId: Long, val sessionId: String? = null) : Screen() {

    @Composable
    override fun Content() {
        if (!ifSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val source = Injekt.get<SourceManager>().getOrStub(sourceId)
        val navigator = LocalNavigator.currentOrThrow
        var domainForwardingSource by rememberSaveable { mutableStateOf<String?>(null) }

        domainForwardingSource?.let { origin ->
            DomainForwardingDialog(
                manager = Injekt.get<NetworkHelper>().domainForwarding,
                initialSource = origin,
                lockSource = true,
                onDismissRequest = { domainForwardingSource = null },
            )
        }

        Scaffold(
            topBar = {
                AppBar(
                    title = source.getNameForMangaInfo(),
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

            val model = viewModel<PluginSettingsViewModel>(
                factory = viewModelFactory { initializer { PluginSettingsViewModel(source, sessionId) } },
            )
            PluginSettingsContent(sourceId, model, contentPadding) { domainForwardingSource = it }
        }
    }
}
