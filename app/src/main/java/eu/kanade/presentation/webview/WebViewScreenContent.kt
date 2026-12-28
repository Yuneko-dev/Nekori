package eu.kanade.presentation.webview

import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.jsruntime.PluginWebViewSessions
import eu.kanade.tachiyomi.ui.webview.BrowserLaunch
import eu.kanade.tachiyomi.ui.webview.WebViewViewModel
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.toast
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun WebViewScreenContent(launch: BrowserLaunch, onNavigateUp: () -> Unit, onUrlChange: (String?) -> Unit) {
    val context = LocalContext.current
    if (!remember { WebViewUtil.supportsWebView(context) }) {
        LaunchedEffect(Unit) {
            context.toast(MR.strings.information_webview_required, Toast.LENGTH_LONG)
            onNavigateUp()
        }
        return
    }
    val browser = assistedMetroViewModel<WebViewViewModel, WebViewViewModel.Factory> { create(launch) }
    val sessions by PluginWebViewSessions.sessions.collectAsStateWithLifecycle()
    val plugin = sessions.find { it.id == browser.selected }
    val tab = browser.current
    if (tab == null && plugin == null) {
        LaunchedEffect(browser.selected) { browser.selectRemaining() }
        return
    }

    val window = tab?.window
    val popup = tab != null && tab.windows.size > 1
    val url = window?.url ?: tab?.pendingUrl
    val newTab = stringResource(TDMR.strings.browser_new_tab)
    fun BrowserTab.item() = BrowserTabItem(
        id,
        this.window?.title ?: newTab,
        this.window?.url ?: pendingUrl,
        favicon = this.window?.favicon,
    )
    val pluginItems = sessions.map {
        BrowserTabItem(it.id, it.pluginName, it.url, it.showRequestToken != null, it.visible)
    }
    val item = tab?.item() ?: pluginItems.first { it.id == plugin?.id }
    var showTabs by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    LaunchedEffect(url) { onUrlChange(url) }
    LaunchedEffect(Unit) { if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true) }

    fun close() {
        when {
            popup && window != null -> tab?.closeWindow(window)
            browser.tabs.size > 1 -> confirmClose = true
            else -> onNavigateUp()
        }
    }
    fun back() {
        if (window?.view?.canGoBack() == true) window.view.goBack() else close()
    }

    val tabsButton: @Composable () -> Unit = {
        BrowserTabsButton(browser.tabs.size + sessions.size, pluginItems.count { it.requested }) { showTabs = true }
    }
    val navigate: (String) -> Unit = { if (tab != null) browser.navigate(tab, it) }
    Scaffold(
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal),
        topBar = {
            Column(Modifier.statusBarsPadding()) {
                BrowserToolbar(item, tab, ::close, navigate)
                if (window?.cloudflare == true) {
                    val uriHandler = LocalUriHandler.current
                    WarningBanner(
                        textRes = MR.strings.information_cloudflare_help,
                        modifier = Modifier.clickable {
                            uriHandler.openUri("https://nekori.yuneko.dev/docs/guides/troubleshooting/#cloudflare")
                        },
                    )
                }
                if (plugin?.loading == true || tab?.pendingUrl != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (window != null && window.progress < 100) {
                    LinearProgressIndicator(progress = { window.progress / 100f }, modifier = Modifier.fillMaxWidth())
                }
            }
        },
        bottomBar = {
            Box(contentAlignment = Alignment.BottomCenter) {
                BrowserNavigationBar(browser, ::back, tabsButton)
                Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime))
            }
        },
        snackbarHost = { PluginWebViewNotice { browser.select(it.id, it.showRequestToken) } },
    ) { padding ->
        if (popup || window?.canGoBack == true || browser.tabs.size > 1) BackHandler(onBack = ::back)
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            when {
                plugin != null -> key(plugin.id) { PluginWebViewContent(plugin, browser) }
                window != null -> key(window) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { FrameLayout(it).also(window::attach) },
                        onRelease = window::detach,
                    )
                }
                tab != null && url == null -> BrowserStartPage(item, tab, navigate)
            }
        }
    }

    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text(stringResource(TDMR.strings.browser_close_tabs, browser.tabs.size)) },
            text = { Text(stringResource(TDMR.strings.browser_close_tabs_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClose = false
                        onNavigateUp()
                    },
                ) { Text(stringResource(MR.strings.action_close)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClose = false }) { Text(stringResource(MR.strings.action_cancel)) }
            },
        )
    }
    window?.link?.let { BrowserLinkMenu(window, it) }
    if (showTabs) {
        BrowserTabsSheet(
            userTabs = browser.tabs.map { it.item() },
            pluginTabs = pluginItems,
            selectedId = browser.selected,
            onSelect = { id -> browser.select(id, sessions.find { it.id == id }?.showRequestToken) },
            onClose = browser::close,
            onNewTab = { browser.newTab() },
            onDismiss = { showTabs = false },
        )
    }
    window?.proposal?.let { proposal ->
        AlertDialog(
            onDismissRequest = window.blocker::invalidate,
            title = { Text(stringResource(TDMR.strings.browser_popup_blocked)) },
            text = { Text(proposal.url, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = { proposal.consume()?.let(window.tab::openApproved) }) {
                    Text(stringResource(TDMR.strings.action_open_external_link))
                }
            },
            dismissButton = {
                TextButton(onClick = window.blocker::invalidate) { Text(stringResource(TDMR.strings.browser_deny)) }
            },
        )
    }
}
