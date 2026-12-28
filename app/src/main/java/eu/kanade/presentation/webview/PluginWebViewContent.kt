package eu.kanade.presentation.webview

import android.widget.FrameLayout
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import eu.kanade.tachiyomi.jsruntime.PluginWebViewSession
import eu.kanade.tachiyomi.jsruntime.PluginWebViewSessions
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.ui.webview.WebViewViewModel
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource

/** An invitation, never a navigation triggered by a website or a background task. */
@Composable
fun PluginWebViewNotice(modifier: Modifier = Modifier, onOpen: ((PluginWebViewSession) -> Unit)? = null) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (lifecycle != Lifecycle.State.RESUMED) return
    val pages by PluginWebViewSessions.sessions.collectAsStateWithLifecycle()
    val page = pages.maxByOrNull { it.showRequestToken ?: 0 } ?: return
    val token = page.showRequestToken ?: return
    val host = remember { SnackbarHostState() }
    val context = LocalContext.current
    val message = stringResource(TDMR.strings.browser_plugin_request, page.pluginName)
    val action = stringResource(TDMR.strings.action_open_external_link)
    LaunchedEffect(token) {
        val result = host.showSnackbar(message, action, duration = SnackbarDuration.Long)
        if (result == SnackbarResult.ActionPerformed &&
            PluginWebViewSessions.sessions.value.any { it.id == page.id && it.showRequestToken == token }
        ) {
            if (onOpen != null) onOpen(page) else context.startActivity(WebViewActivity.pluginIntent(context, token))
        }
    }
    SnackbarHost(
        host,
        if (onOpen == null) modifier.navigationBarsPadding().imePadding().padding(bottom = 80.dp) else modifier,
    )
}

@Composable
internal fun PluginWebViewContent(page: PluginWebViewSession, browser: WebViewViewModel) {
    val activity = LocalActivity.current ?: return
    val container = remember(activity, page.id) { FrameLayout(activity) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val token = browser.requestToken

    fun present(request: Long?) {
        PluginWebViewSessions.attach(page.id, activity, request)?.let { container.addView(it) }
    }

    LaunchedEffect(token, lifecycle) {
        if (lifecycle == Lifecycle.State.RESUMED && token != null) {
            browser.requestToken = null
            present(token)
        }
    }
    DisposableEffect(container) {
        onDispose { PluginWebViewSessions.detach(page.id, container) }
    }

    Column(Modifier.fillMaxSize()) {
        BrowserPluginPage(
            pluginName = page.pluginName,
            visible = page.presentationRequested,
            onOpen = { present(page.showRequestToken) },
            onHide = { PluginWebViewSessions.hide(page.id) },
        )
        if (page.presentationRequested) {
            AndroidView(factory = { container }, modifier = Modifier.fillMaxSize())
        }
    }
}
