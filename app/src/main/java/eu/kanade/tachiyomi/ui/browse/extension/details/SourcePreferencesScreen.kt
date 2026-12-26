package eu.kanade.tachiyomi.ui.browse.extension.details

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.core.util.ifSourcesLoaded
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.more.settings.screen.ResetSettingsAction
import eu.kanade.presentation.more.settings.screen.advanced.DomainForwardingDialog
import eu.kanade.presentation.more.settings.widget.SwitchPreferenceWidget
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.util.system.toast
import mihon.app.di.appGraph
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.collectAsState

class SourcePreferencesScreen(val sourceId: Long, val sessionId: String? = null) : Screen() {

    @Composable
    override fun Content() {
        if (!ifSourcesLoaded()) {
            LoadingScreen()
            return
        }

        val context = LocalContext.current
        val appGraph = context.appGraph
        val source = appGraph.sourceManager.getOrStub(sourceId)
        val navigator = LocalNavigator.currentOrThrow
        val model = if (source is JsSource) {
            assistedMetroViewModel<PluginSettingsViewModel, PluginSettingsViewModel.Factory> {
                create(source, sessionId)
            }
        } else {
            null
        }
        val state = model?.state?.collectAsState()?.value
        if (state?.resetFailed == true) {
            val error = stringResource(TDMR.strings.plugin_settings_reset_failed)
            LaunchedEffect(Unit) { context.toast(error) }
        }
        val reversed = appGraph.libraryPreferences.reversedChapterSources
        val hidden = remember(appGraph) { appGraph.sourcePreferences.hideCustomHomepageChipsSources() }
        val key = sourceId.toString()
        val reverseChapters = key in reversed.collectAsState().value
        val hideChips = key in hidden.collectAsState().value
        fun Preference<Set<String>>.setForSource(checked: Boolean) {
            getAndSet { if (checked) it + key else it - key }
        }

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
                    actions = {
                        if (model == null || state == null) return@AppBar
                        if (state.resetting) {
                            CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
                        } else {
                            val confirmation = stringResource(TDMR.strings.plugin_settings_reset_confirm)
                            ResetSettingsAction(
                                enabled = state.canReset,
                                confirmLabel = stringResource(TDMR.strings.settings_reset_to_defaults),
                                message = if (state.resetRequiresRestart) {
                                    "$confirmation\n\n${stringResource(MR.strings.requires_app_restart)}"
                                } else {
                                    confirmation
                                },
                            ) {
                                if (reverseChapters) reversed.setForSource(false)
                                if (hideChips) hidden.setForSource(false)
                                model.reset()
                            }
                        }
                    },
                    scrollBehavior = it,
                )
            },
        ) { contentPadding ->
            if (model == null || state == null) {
                EmptyScreen(
                    message = stringResource(MR.strings.source_not_installed, source.name),
                    modifier = Modifier.padding(contentPadding),
                )
                return@Scaffold
            }

            PluginSettingsContent(sourceId, model, state, contentPadding) {
                item {
                    SwitchPreferenceWidget(
                        title = stringResource(TDMR.strings.source_pref_reverse_chapter_list_title),
                        subtitle = stringResource(TDMR.strings.source_pref_reverse_chapter_list_summary),
                        checked = reverseChapters,
                        enabled = !state.resetting,
                        onCheckedChanged = { reversed.setForSource(it) },
                    )
                }
                item {
                    TextPreferenceWidget(
                        title = stringResource(TDMR.strings.domain_forwarding_title),
                        subtitle = stringResource(TDMR.strings.domain_forwarding_plugin_summary),
                        onPreferenceClick = state.baseUrl?.takeUnless { state.resetting }
                            ?.let { { domainForwardingSource = it } },
                    )
                }
                item {
                    SwitchPreferenceWidget(
                        title = stringResource(TDMR.strings.source_pref_hide_custom_homepage_chips_title),
                        subtitle = stringResource(TDMR.strings.source_pref_hide_custom_homepage_chips_summary),
                        checked = hideChips,
                        enabled = !state.resetting,
                        onCheckedChanged = { hidden.setForSource(it) },
                    )
                }
            }
        }
    }
}
