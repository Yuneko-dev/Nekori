package eu.kanade.tachiyomi.ui.webview

import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.WebView
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.ReaderActivityFeedbackTestSupport
import mihon.app.di.appGraph
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import java.util.concurrent.atomic.AtomicReference

// OEM background-start restrictions may otherwise stall startActivitySync before the first Activity.
internal fun launchBrowser(url: String): WebViewActivity {
    val instrumentation = DevToolsLiteUi.instrumentation
    val context = instrumentation.targetContext
    val command = "am start -W -n ${context.packageName}/${MainActivity::class.java.name}"
    ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
        .bufferedReader().use { check("Status: ok" in it.readText()) }
    return instrumentation.startActivitySync(
        WebViewActivity.newIntent(context, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as WebViewActivity
}

@OptIn(InternalComposeUiApi::class)
internal class BrowserTestUi(url: String, strict: Boolean = false, adBlock: Boolean = false) : AutoCloseable {
    val ui = DevToolsLiteUi
    val instrumentation = ui.instrumentation
    val context = instrumentation.targetContext
    private val preferences = context.appGraph.networkPreferences
    private val originalStrict = preferences.browserStrictPopups.get()
    private val originalAdBlock = preferences.browserAdBlock.get()
    val activity: WebViewActivity

    init {
        preferences.browserStrictPopups.set(strict)
        preferences.browserAdBlock.set(adBlock)
        activity = launchBrowser(url)
    }

    override fun close() {
        try {
            instrumentation.runOnMainSync { if (!activity.isFinishing) activity.finish() }
            ui.await("Browser destroyed") { activity.isDestroyed }
        } finally {
            preferences.browserStrictPopups.set(originalStrict)
            preferences.browserAdBlock.set(originalAdBlock)
        }
    }

    fun page(path: String): WebView {
        val result = AtomicReference<WebView>()
        ui.await("Attached page $path") {
            val view = ui.webViews(activity.window.decorView).singleOrNull {
                it.url?.let(Uri::parse)?.path == path &&
                    it.isAttachedToWindow && it.width > 0 && it.height > 0
            }
            if (view != null) result.set(view)
            view != null
        }
        return requireNotNull(result.get()).also {
            ui.awaitJs(it, "window.pageReady === true && window.receivedPath === ${org.json.JSONObject.quote(path)}")
        }
    }

    fun evaluate(view: WebView, script: String) = ReaderActivityFeedbackTestSupport.evaluate(view, script)

    fun string(view: WebView, script: String) = JSONTokener(evaluate(view, script)).nextValue() as String

    fun tap(view: WebView, id: String, longPress: Boolean = false) {
        evaluate(view, "document.getElementById('$id').scrollIntoView({block:'center'})")
        ui.await("WebView ready for touch") { view.isShown && view.hasWindowFocus() && view.width > 0 }
        val frame = java.util.concurrent.CountDownLatch(1)
        instrumentation.runOnMainSync {
            view.postVisualStateCallback(
                0,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        view.postOnAnimation { frame.countDown() }
                    }
                },
            )
        }
        check(frame.await(5, java.util.concurrent.TimeUnit.SECONDS))
        ui.tap(view, "document.getElementById('$id')", longPress)
    }

    fun label(resource: StringResource) = context.stringResource(resource)

    fun click(resource: StringResource) {
        ui.click(label(resource))
        if (resource == TDMR.strings.browser_new_tab) {
            ui.await("New tab ready for input") {
                ui.semantics().any { ui.matches(it, label(TDMR.strings.browser_title)) } &&
                    ui.webViews(activity.window.decorView).isEmpty()
            }
        }
    }

    fun has(resource: StringResource): Boolean {
        val found = AtomicReference(false)
        instrumentation.runOnMainSync { found.set(ui.semantics().any { ui.matches(it, label(resource)) }) }
        return found.get()
    }

    fun back() = instrumentation.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }

    fun toggle(resource: StringResource) {
        click(MR.strings.action_menu_overflow_description)
        click(resource)
        if (resource != TDMR.strings.browser_desktop_site) {
            ui.await("Dismiss overflow sheet") {
                ui.semantics().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.Dismiss)?.action }
                    ?.invoke() == true
            }
        }
        ui.await("Overflow dismissed") {
            activity.hasWindowFocus() && ui.semantics().none { ui.matches(it, label(resource)) }
        }
    }

    fun navigate(url: String) = enterBrowserAddress(url)

    fun tabs(count: Int) = ui.click(context.stringResource(TDMR.strings.browser_tabs, count))

    fun select(title: String, count: Int) {
        tabs(count)
        ui.click(title)
    }

    fun closeTab(title: String) = ui.click(context.stringResource(TDMR.strings.browser_close_named_tab, title))

    fun assertAttached(view: WebView) = ui.await("Original live WebView reattached") { view.isAttachedToWindow }

    fun assertNoProposal() = assertEquals(false, has(TDMR.strings.browser_popup_blocked))

    fun awaitNoProposal() = ui.await("Stale popup actions dismissed") {
        ui.semantics().none { ui.matches(it, label(TDMR.strings.browser_popup_blocked)) }
    }

    fun awaitProposal() = ui.await("Native popup proposal") {
        ui.semantics().any { ui.matches(it, label(TDMR.strings.browser_popup_blocked)) }
    }
}

@OptIn(InternalComposeUiApi::class)
internal fun enterBrowserAddress(url: String) {
    val ui = DevToolsLiteUi
    val label = ui.instrumentation.targetContext.stringResource(TDMR.strings.browser_address)
    ui.instrumentation.waitForIdleSync()
    ui.await("Browser address focused") {
        val field = ui.semantics().firstOrNull {
            ui.matches(it, label) && it.config.getOrNull(SemanticsActions.SetText) != null
        } ?: return@await false
        if (field.config.getOrNull(SemanticsProperties.Focused) == true) return@await true
        field.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
        false
    }
    ui.await("Edit browser address") {
        val field = ui.semantics().firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }
        field?.config?.getOrNull(SemanticsActions.SetText)?.action?.invoke(AnnotatedString(url)) == true
    }
    ui.await("Submit browser address") {
        ui.semantics().firstOrNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text == url }
            ?.config?.getOrNull(SemanticsActions.OnImeAction)?.action?.invoke() == true
    }
}
