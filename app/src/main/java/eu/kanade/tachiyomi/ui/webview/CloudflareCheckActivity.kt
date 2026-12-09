package eu.kanade.tachiyomi.ui.webview

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.network.interceptor.CloudflareVerifier
import eu.kanade.tachiyomi.network.interceptor.cfClearanceIn
import eu.kanade.tachiyomi.network.interceptor.isNewClearance
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.setUserAgent
import eu.kanade.tachiyomi.util.view.setComposeContent
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Shows a site's Cloudflare check so the person can complete it. Closes by itself once the
 * site sets a new `cf_clearance` cookie; closing it by hand gives up. Nothing on the page is
 * clicked or filled in by the app.
 */
class CloudflareCheckActivity : BaseActivity() {

    private var check: PendingCheck? = null
    private var webView: WebView? = null
    private val handler = Handler(Looper.getMainLooper())

    private val watch = object : Runnable {
        override fun run() {
            val current = check ?: return
            if (current.result.isDone) {
                finish()
                return
            }
            if (current.passed()) {
                current.result.complete(CloudflareVerifier.Result.PASSED)
                finish()
                return
            }
            handler.postDelayed(this, WATCH_INTERVAL_MS)
        }
    }

    init {
        registerSecureActivity(this)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pending = intent.getStringExtra(CHECK_ID_KEY)?.let { checks[it] }
        if (pending == null || pending.result.isDone) {
            finish()
            return
        }
        check = pending
        val host = pending.url.toHttpUrlOrNull()?.host ?: pending.url

        setComposeContent {
            Scaffold(
                topBar = {
                    AppBar(
                        title = stringResource(TDMR.strings.cloudflare_check_title),
                        subtitle = host,
                        navigateUp = { finish() },
                        navigationIcon = Icons.Outlined.Close,
                        scrollBehavior = it,
                    )
                },
            ) { contentPadding ->
                Column(modifier = Modifier.padding(contentPadding)) {
                    Text(
                        text = stringResource(TDMR.strings.cloudflare_check_explanation, host),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            WebView(context).also { view ->
                                view.setDefaultSettings()
                                view.setUserAgent(pending.userAgent)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
                                view.webViewClient = object : WebViewClient() {
                                    override fun onPageFinished(view: WebView, url: String) {
                                        handler.removeCallbacks(watch)
                                        watch.run()
                                    }
                                }
                                view.loadUrl(pending.url)
                                webView = view
                            }
                        },
                    )
                }
            }
        }
        handler.postDelayed(watch, WATCH_INTERVAL_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacks(watch)
        if (isFinishing) {
            check?.let {
                it.result.complete(
                    if (it.passed()) CloudflareVerifier.Result.PASSED else CloudflareVerifier.Result.DECLINED,
                )
            }
        }
        webView?.run {
            stopLoading()
            destroy()
        }
        webView = null
        super.onDestroy()
    }

    private class PendingCheck(
        val url: String,
        val userAgent: String,
        val oldClearance: String?,
    ) {
        val result = CompletableFuture<CloudflareVerifier.Result>()

        fun passed(): Boolean = isNewClearance(cfClearanceIn(CookieManager.getInstance().getCookie(url)), oldClearance)
    }

    /**
     * Opens the check while the app is on screen and waits for it. In the background nothing
     * opens and the answer is [CloudflareVerifier.Result.NOT_SHOWN].
     */
    @Inject
    @SingleIn(AppScope::class)
    @ContributesBinding(AppScope::class)
    class Launcher(private val context: Context) : CloudflareVerifier {

        override fun verify(
            url: String,
            userAgent: String,
            oldClearance: String?,
            isCancelled: () -> Boolean,
        ): CloudflareVerifier.Result {
            val inForeground = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!inForeground || !WebViewUtil.supportsWebView(context)) return CloudflareVerifier.Result.NOT_SHOWN

            val id = UUID.randomUUID().toString()
            val pending = PendingCheck(url, userAgent, oldClearance)
            checks[id] = pending
            try {
                context.startActivity(
                    Intent(context, CloudflareCheckActivity::class.java)
                        .putExtra(CHECK_ID_KEY, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CHECK_TIMEOUT_MS)
                while (true) {
                    try {
                        return pending.result.get(WATCH_INTERVAL_MS, TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        if (isCancelled() || System.nanoTime() >= deadline) {
                            // The screen sees the answer and closes.
                            pending.result.complete(CloudflareVerifier.Result.DECLINED)
                            return pending.result.get()
                        }
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Cloudflare check could not be shown" }
                pending.result.complete(CloudflareVerifier.Result.NOT_SHOWN)
                return pending.result.get()
            } finally {
                checks.remove(id)
            }
        }
    }

    companion object {
        private const val CHECK_ID_KEY = "cloudflare_check_id"
        private const val WATCH_INTERVAL_MS = 500L

        /**
         * The person's time for the check. With the hidden attempt before it (up to 30 s) it
         * stays within a plugin call's 90 s and the app client's two-minute call limit.
         */
        private const val CHECK_TIMEOUT_MS = 60_000L

        private val checks = ConcurrentHashMap<String, PendingCheck>()
    }
}
