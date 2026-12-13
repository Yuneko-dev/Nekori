package eu.kanade.tachiyomi.ui.browse.extension

import android.app.Application
import androidx.lifecycle.viewModelScope
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.components.SEARCH_DEBOUNCE_MILLIS
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.jsplugin.JsPluginManager
import eu.kanade.tachiyomi.jsplugin.model.InstalledJsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPlugin
import eu.kanade.tachiyomi.jsplugin.model.JsPluginRepository
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.util.system.LocaleHelper
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import mihon.core.viewmodel.StateViewModel
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class NovelExtensionsViewModel(
    private val preferences: SourcePreferences = Injekt.get(),
    private val jsPluginManager: JsPluginManager = Injekt.get(),
) : StateViewModel<ExtensionScreenState>(ExtensionScreenState()) {

    private val installSteps = MutableStateFlow<Map<String, InstallStep>>(emptyMap())
    private val context = Injekt.get<Application>()

    init {
        viewModelScope.launchIO {
            val listings = combine(
                jsPluginManager.availableCatalog,
                jsPluginManager.installedPlugins,
                jsPluginManager.repositories,
            ) { catalog, installed, repositories ->
                catalog.toExtensions(installed, repositories, jsPluginManager::getIconUrl)
            }
            combine(
                state.map { it.searchQuery }.distinctUntilChanged().debounce(SEARCH_DEBOUNCE_MILLIS),
                listings,
                jsPluginManager.isLoading,
                installSteps,
                preferences.enabledLanguages.changes(),
            ) { query, extensions, loading, steps, enabledLanguages ->
                val filtered = extensions.filter { extension ->
                    val search = query?.trim().orEmpty()
                    search.isEmpty() ||
                        extension.name.contains(search, ignoreCase = true) ||
                        extension.lang.contains(search, ignoreCase = true) ||
                        extension.sources.any {
                            it.baseUrl.contains(search, ignoreCase = true) ||
                                it.id == search.toLongOrNull()
                        }
                }

                val languages = mutableMapOf<String, String>()
                fun displayName(lang: String) = languages.getOrPut(lang) {
                    LocaleHelper.getSourceDisplayName(lang, context)
                }

                fun Extension.JsPlugin.toUiItem() = ExtensionUiModel.Item(
                    extension = this,
                    installStep = steps[pkgName] ?: InstallStep.Idle,
                    facts = listOfNotNull(
                        lang.takeIf { it.isNotBlank() }?.let(::displayName),
                        versionName.takeIf { it.isNotBlank() },
                    ).joinToString(" \u2022 "),
                )

                val updates = filtered.filter { it.hasUpdate }.map { it.toUiItem() }
                val installedItems = filtered
                    .filter { it.isInstalled && !it.hasUpdate }
                    .map { it.toUiItem() }
                val availableItems = filtered
                    .filter { !it.isInstalled && it.lang in enabledLanguages }
                    .groupBy { it.lang }
                    .toSortedMap(LocaleHelper.comparator)
                    .map { (lang, items) ->
                        ExtensionUiModel.Header.Text(displayName(lang)) to
                            items.map { it.toUiItem() }
                    }

                buildMap {
                    if (updates.isNotEmpty()) {
                        put(ExtensionUiModel.Header.Resource(MR.strings.ext_updates_pending), updates)
                    }
                    if (installedItems.isNotEmpty()) {
                        put(ExtensionUiModel.Header.Resource(MR.strings.ext_installed), installedItems)
                    }
                    putAll(availableItems)
                } to Pair(updates.size, loading)
            }.collectLatest { (items, status) ->
                mutableState.update {
                    it.copy(
                        isLoading = status.second && items.isEmpty(),
                        items = items,
                        updates = status.first,
                    )
                }
            }
        }

        findAvailableExtensions()
    }

    fun search(query: String?) {
        mutableState.update { it.copy(searchQuery = query) }
    }

    fun updateAllExtensions() {
        state.value.items.values.flatten()
            .map { it.extension }
            .filterIsInstance<Extension.JsPlugin>()
            .filter { it.hasUpdate }
            .forEach(::installJsPlugin)
    }

    fun installJsPlugin(extension: Extension.JsPlugin) {
        if (installSteps.value[extension.pkgName]?.isCompleted() == false) return
        val install = jsPluginManager.prepareJsPluginInstall(extension) ?: return
        installSteps.update { it + (extension.pkgName to InstallStep.Pending) }
        viewModelScope.launchIO {
            installSteps.update { it + (extension.pkgName to InstallStep.Downloading) }
            if (install()) {
                installSteps.update { it - extension.pkgName }
            } else {
                installSteps.update { it + (extension.pkgName to InstallStep.Error) }
            }
        }
    }

    fun uninstallExtension(extension: Extension.JsPlugin) {
        viewModelScope.launchIO {
            if (!jsPluginManager.uninstallPlugin(extension.pkgName.removePrefix(JsPlugin.PKG_PREFIX))) {
                withUIContext { context.toast(TDMR.strings.plugin_uninstall_failed) }
            }
        }
    }

    suspend fun resolveWebViewUrl(extension: Extension.JsPlugin): String {
        val source = jsPluginManager.getSource(extension.sources.first().id) as? JsSource
        return runCatching { source?.resolveUrl("").orEmpty() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: source?.baseUrl
            ?: extension.sources.first().baseUrl
    }

    fun findAvailableExtensions() {
        viewModelScope.launchIO {
            mutableState.update { it.copy(isRefreshing = true) }
            jsPluginManager.refreshAvailablePlugins(forceRefresh = true)
            mutableState.update { it.copy(isRefreshing = false) }
        }
    }
}

/** Capture the row and the installed generation before dispatch, never after a queued removal. */
internal fun JsPluginManager.prepareJsPluginInstall(row: Extension.JsPlugin): (suspend () -> Boolean)? {
    val id = row.pkgName.removePrefix(JsPlugin.PKG_PREFIX)
    val expected = if (row.isInstalled) {
        if (!row.hasUpdate) return null
        getInstalledPlugin(id) ?: return null
    } else {
        null
    }
    return { installPlugin(id, row.repoUrl, expected, row.versionName) }
}

internal fun JsPluginManager.AvailableCatalog.toExtensions(
    installed: List<InstalledJsPlugin>,
    repositories: List<JsPluginRepository>,
    iconUrl: (JsPlugin) -> String,
): List<Extension.JsPlugin> {
    val repos = repositories.associateBy { JsPluginManager.normalizeRepositoryUrl(it.url) }
    val local = installed.associateByTo(linkedMapOf()) { it.plugin.id }
    val visible = forRepositories(repositories)
    return buildList {
        for (plugin in visible.plugins) {
            add(plugin.toExtension(local.remove(plugin.id), iconUrl(plugin), repos))
        }
        for (unlisted in local.values) {
            add(unlisted.plugin.toExtension(unlisted, iconUrl(unlisted.plugin), repos, visible.refreshedRepositories))
        }
    }
}

internal fun JsPlugin.toExtension(
    installed: InstalledJsPlugin?,
    iconUrl: String,
    repositories: Map<String, JsPluginRepository> = emptyMap(),
    checkedForAbsence: Set<String> = emptySet(),
): Extension.JsPlugin {
    val availableVersion = version.toVersionCode()
    val langCode = langCode()
    val repoUrl = repositoryUrl ?: installed?.repositoryUrl.orEmpty()
    val normalized = JsPluginManager.normalizeRepositoryUrl(repoUrl)
    val repo = repositories[normalized]
    return Extension.JsPlugin(
        name = name,
        pkgName = pkgName(),
        versionName = version,
        versionCode = availableVersion,
        libVersion = 0.0,
        lang = langCode,
        contentWarning = contentWarning,
        defaultContentType = defaultContentType,
        isNovel = true,
        sources = listOf(
            Extension.Available.Source(
                id = sourceId(),
                lang = langCode,
                name = name,
                baseUrl = baseUrl,
            ),
        ),
        iconUrl = iconUrl,
        repoUrl = repoUrl,
        repoName = repo?.name?.takeIf { it.isNotBlank() }
            ?: normalized.takeIf { it.isNotBlank() }?.let { JsPluginRepository.nameFromUrl(it) },
        isObsolete = installed != null && repo?.enabled == true && normalized in checkedForAbsence,
        isInstalled = installed != null,
        hasUpdate = installed != null && JsPluginManager.isNewerVersion(version, installed.installedVersion),
    )
}

private fun String.toVersionCode(): Long =
    split('.')
        .take(4)
        .fold(0L) { result, part -> result * 1000 + (part.toLongOrNull() ?: 0L) }
