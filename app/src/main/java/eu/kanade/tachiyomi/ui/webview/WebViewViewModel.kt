package eu.kanade.tachiyomi.ui.webview

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import eu.kanade.presentation.webview.BrowserAdBlock
import eu.kanade.presentation.webview.BrowserTab
import eu.kanade.presentation.webview.BrowserUrl
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.jsruntime.PluginWebViewSessions
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.novel.TDMR

data class BrowserLaunch(val url: String?, val title: String?, val sourceId: Long?, val requestToken: Long? = null)

@AssistedInject
class WebViewViewModel(
    @Assisted launch: BrowserLaunch,
    sourceManager: SourceManager,
    private val context: Context,
    private val network: NetworkHelper,
    private val preferences: NetworkPreferences,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey(Factory::class)
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(launch: BrowserLaunch): WebViewViewModel
    }

    internal val tabs = mutableStateListOf<BrowserTab>()
    internal var selected by mutableStateOf<String?>(null)
        private set
    internal val current get() = tabs.find { it.id == selected }
    internal var requestToken by mutableStateOf<Long?>(null)
    internal var strict by mutableStateOf(preferences.browserStrictPopups.get())
        private set
    internal var adBlock by mutableStateOf(preferences.browserAdBlock.get())
        private set
    private var filterPreparation: Job? = null

    init {
        val request = launch.requestToken?.let { token ->
            PluginWebViewSessions.sessions.value.find { it.showRequestToken == token }
        }
        if (request != null) {
            select(request.id, request.showRequestToken)
        } else {
            val tab = newTab()
            val source = launch.sourceId?.let(sourceManager::get) as? JsSource
            if (launch.url != null && launch.url.toHttpUrlOrNull() != null) {
                if (source != null) {
                    tab.storageOrigin = BrowserUrl.origin(launch.url)
                    viewModelScope.launch {
                        val allowed = try {
                            source.usesWebStorage()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) { "Could not read WebView storage capability" }
                            false
                        }
                        if (allowed && tab in tabs) {
                            tab.saveStorage = source::saveWebStorageSnapshot
                            tab.window?.captureStorage()
                        }
                    }
                }
                navigate(tab, launch.url, launch.title)
            }
        }
    }

    internal fun newTab(url: String? = null, background: Boolean = false): BrowserTab {
        val tab = BrowserTab(context.applicationContext, network.defaultUserAgentProvider(), this)
        tabs.add(tab)
        if (!background) select(tab.id)
        if (url != null) navigate(tab, url)
        return tab
    }

    internal fun select(id: String, token: Long? = null) {
        current?.window?.blocker?.invalidate()
        selected = id
        requestToken = token
    }

    internal fun navigate(tab: BrowserTab, url: String, title: String? = null) {
        if (tab !in tabs) return
        tab.requestNavigation(url, title)
        if (!adBlock || filterPreparation?.isCompleted == true) tab.navigatePending() else prepareFilters()
    }

    internal fun changeStrict(enabled: Boolean) {
        preferences.browserStrictPopups.set(enabled)
        strict = enabled
        tabs.forEach { tab -> tab.windows.forEach { it.blocker.setEnabled(enabled) } }
    }

    internal fun changeAdBlock(enabled: Boolean) {
        preferences.browserAdBlock.set(enabled)
        setFiltering(enabled)
        if (enabled) prepareFilters() else tabs.forEach(BrowserTab::navigatePending)
    }

    private fun setFiltering(enabled: Boolean) {
        adBlock = enabled
        tabs.forEach { tab -> tab.windows.forEach { it.filter = enabled } }
    }

    private fun prepareFilters() {
        if (filterPreparation?.isActive == true) return
        filterPreparation = viewModelScope.launch {
            try {
                BrowserAdBlock.prepare(context, network.client, appScope)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e !is Exception && e !is LinkageError) throw e
                logcat(LogPriority.ERROR, e) { "Browser filters unavailable" }
                if (adBlock) {
                    setFiltering(false)
                    context.toast(TDMR.strings.browser_filter_error)
                }
            }
            tabs.forEach(BrowserTab::navigatePending)
        }
    }

    internal fun close(id: String) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index >= 0) {
            tabs.removeAt(index).close()
        } else {
            PluginWebViewSessions.close(id)
        }
        if (selected == id) selectRemaining(index)
    }

    internal fun selectRemaining(index: Int = 0) {
        val next = (tabs.getOrNull(index) ?: tabs.lastOrNull())?.id
            ?: PluginWebViewSessions.sessions.value.firstOrNull()?.id
        if (next == null) newTab() else select(next)
    }

    override fun onCleared() {
        tabs.forEach { it.close() }
        tabs.clear()
    }

    fun shareWebpage(context: Context, url: String) {
        try {
            context.startActivity(url.toUri().toShareIntent(context, type = "text/plain"))
        } catch (e: Exception) {
            context.toast(e.message)
        }
    }

    fun openInBrowser(context: Context, url: String) {
        context.openInBrowser(url, forceDefaultBrowser = true)
    }

    fun clearCookies(url: String) {
        url.toHttpUrlOrNull()?.let { network.cookieJar.remove(it) }
    }
}

internal fun Map<String, String>.withDefaultUserAgent(userAgent: String): Map<String, String> =
    filterKeys { !it.equals("user-agent", ignoreCase = true) } + ("User-Agent" to userAgent)
