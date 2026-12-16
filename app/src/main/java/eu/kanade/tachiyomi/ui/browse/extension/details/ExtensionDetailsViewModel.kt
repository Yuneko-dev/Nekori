package eu.kanade.tachiyomi.ui.browse.extension.details

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.domain.extension.interactor.ExtensionSourceItem
import eu.kanade.domain.extension.interactor.GetExtensionSources
import eu.kanade.domain.source.interactor.ToggleIncognito
import eu.kanade.domain.source.interactor.ToggleSource
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.browse.extension.toExtension
import eu.kanade.tachiyomi.util.system.LocaleHelper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import tachiyomi.core.common.util.system.logcat

@AssistedInject
class ExtensionDetailsViewModel(
    @Assisted pkgName: String,
    context: Context,
    private val network: NetworkHelper,
    private val getExtensionSources: GetExtensionSources,
    private val toggleSource: ToggleSource,
    private val toggleIncognito: ToggleIncognito,
    private val preferences: SourcePreferences,
    private val jsPluginManager: JsPluginManager,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(State())

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey(Factory::class)
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(pkgName: String): ExtensionDetailsViewModel
    }

    private val _events = Channel<ExtensionDetailsEvent>(Channel.BUFFERED)
    val events: Flow<ExtensionDetailsEvent> = _events.receiveAsFlow()
    private var uninstallReported = false

    private fun notifyUninstalled() {
        if (!uninstallReported) {
            uninstallReported = _events.trySend(ExtensionDetailsEvent.Uninstalled).isSuccess
        }
    }

    init {
        viewModelScope.launch {
            launch {
                combine(
                    jsPluginManager.installedPlugins,
                    jsPluginManager.registration,
                ) { installed, registration ->
                    installed.firstOrNull { it.plugin.pkgName() == pkgName } to (registration != null)
                }.collectLatest { (installed, scanned) ->
                    if (installed == null) {
                        if (scanned) notifyUninstalled()
                        return@collectLatest
                    }
                    val extension = installed.plugin.toExtension(
                        installed = installed,
                        iconUrl = jsPluginManager.getIconUrl(installed.plugin),
                    )
                    state.update { it.copy(extension = extension) }
                }
            }
            launch {
                state.map { it.extension }
                    .distinctUntilChanged()
                    .collectLatest { extension ->
                        extension ?: return@collectLatest
                        val pluginSources = extension.sources.mapNotNull { jsPluginManager.getSource(it.id) }
                        getExtensionSources.subscribe(pluginSources)
                            .map {
                                it.sortedWith(
                                    compareBy(
                                        { !it.enabled },
                                        { item ->
                                            item.source.name.takeIf { item.labelAsName }
                                                ?: LocaleHelper.getSourceDisplayName(
                                                    item.source.lang,
                                                    context,
                                                ).lowercase()
                                        },
                                    ),
                                )
                            }
                            .catch { throwable ->
                                logcat(LogPriority.ERROR, throwable)
                                state.update { it.copy(_sources = listOf()) }
                            }
                            .collectLatest { sources ->
                                state.update { it.copy(_sources = sources) }
                            }
                    }
            }
            launch {
                preferences.incognitoExtensions
                    .changes()
                    .map { pkgName in it }
                    .distinctUntilChanged()
                    .collectLatest { isIncognito ->
                        state.update { it.copy(isIncognito = isIncognito) }
                    }
            }
        }
    }

    fun clearCookies() {
        val urls = state.value.sources
            .mapNotNull { (it.source as? JsSource)?.baseUrl }
            .filter { it.isNotEmpty() }
            .distinct()

        val cleared = urls.sumOf {
            try {
                network.cookieJar.remove(it.toHttpUrl())
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to clear cookies for $it" }
                0
            }
        }

        logcat { "Cleared $cleared cookies for: ${urls.joinToString()}" }
    }

    fun uninstallExtension() {
        val extension = state.value.extension ?: return
        viewModelScope.launch {
            if (jsPluginManager.uninstallPlugin(extension.pkgName.removePrefix(JsPlugin.PKG_PREFIX))) {
                notifyUninstalled()
            } else {
                _events.send(ExtensionDetailsEvent.UninstallFailed)
            }
        }
    }

    fun toggleSource(sourceId: Long) {
        toggleSource.await(sourceId)
    }

    fun toggleSources(enable: Boolean) {
        state.value.sources
            .map { it.source.id }
            .takeIf { it.isNotEmpty() }
            ?.let { toggleSource.await(it, enable) }
    }

    fun toggleIncognito(enable: Boolean) {
        state.value.extension?.pkgName?.let { packageName ->
            toggleIncognito.await(packageName, enable)
        }
    }

    @Immutable
    data class State(
        val extension: Extension.JsPlugin? = null,
        val isIncognito: Boolean = false,
        private val _sources: List<ExtensionSourceItem>? = null,
    ) {

        val sources: List<ExtensionSourceItem>
            get() = _sources ?: listOf()

        val isLoading: Boolean
            get() = extension == null || _sources == null
    }
}

sealed interface ExtensionDetailsEvent {
    data object Uninstalled : ExtensionDetailsEvent
    data object UninstallFailed : ExtensionDetailsEvent
}
