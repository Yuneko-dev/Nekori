package eu.kanade.tachiyomi.jsruntime

import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.advance
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.await
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.chapter
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.context
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.evaluate
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.instrumentation
import eu.kanade.tachiyomi.jsruntime.PluginBrowserTestSupport.sessions
import eu.kanade.tachiyomi.ui.webview.DevToolsLiteUi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.novel.TDMR

/** Device acceptance of Browser consent using packaged Hermes and runtime-owned WebViews. */
@RunWith(AndroidJUnit4::class)
class PluginBrowserSessionsDeviceTest {
    private val browser = PluginBrowserTestSupport

    @Test
    fun snackbarConsentAndPluginHideShowRetainTheOriginalDocument(): Unit = runBlocking {
        val id = "browser-roundtrip.test"
        val activity = browser.launch()
        try {
            browser.load(id, "Roundtrip extension")
            val call = chapter(id, "/roundtrip")
            val first = browser.pending(id)
            assertFalse(call.isCompleted)
            assertNull("loadHtml base URL is not a loaded URL", first.url)
            DevToolsLiteUi.click(context.stringResource(TDMR.strings.action_open_external_link))
            val view = browser.visible(id)
            DevToolsLiteUi.awaitJs(view, "window.presented===true")
            evaluate(view, "document.querySelector('input').value='typed';document.querySelector('input').focus()")
            advance(view)
            val second = browser.pending(id)
            assertTrue(first.showRequestToken != second.showRequestToken)
            instrumentation.runOnMainSync {
                assertNull(view.parent)
                assertFalse(view.hasFocus())
                assertFalse(view.isFocusable)
                assertEquals(View.INVISIBLE, view.visibility)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, view.importantForAccessibility)
            }
            // The selected hidden tab keeps its disclosure and explicitly asks permission to open again.
            DevToolsLiteUi.click(context.stringResource(TDMR.strings.browser_open_page))
            assertSame(view, browser.visible(id))
            DevToolsLiteUi.awaitJs(view, "window.presentedAgain===true")
            assertEquals("\"typed\"", evaluate(view, "document.querySelector('input').value"))
            assertEquals("42", evaluate(view, "window.marker"))
            advance(view)
            browser.completed(call, "typed:42")
            await("Completed run removes its tab") { sessions.none { it.pluginId == id } }
        } finally {
            browser.unload(id)
            browser.finish(activity)
        }
    }

    @Test
    fun waitingTabsCanBeOpenedInReverseOrderAndClosingOneCancelsOnlyItsRun(): Unit = runBlocking {
        val firstId = "browser-first.test"
        val secondId = "browser-second.test"
        val activity = browser.launch()
        try {
            browser.load(firstId, "First extension")
            browser.load(secondId, "Second extension")
            val first = chapter(firstId)
            browser.pending(firstId)
            val second = chapter(secondId)
            browser.pending(secondId)
            browser.select("Second extension")
            val secondView = browser.visible(secondId)
            DevToolsLiteUi.awaitJs(secondView, "window.presented===true")
            assertFalse(first.isCompleted)
            assertTrue(sessions.single { it.pluginId == firstId }.showRequestToken != null)
            browser.select("First extension")
            browser.visible(firstId)
            instrumentation.runOnMainSync { assertNull(secondView.parent) }
            browser.closeTab("First extension")
            browser.rejected(first, "WEBVIEW_USER_CANCELLED")
            await("Only the closed extension ends") { sessions.none { it.pluginId == firstId } }
            assertFalse(second.isCompleted)
            browser.select("Second extension")
            DevToolsLiteUi.click(context.stringResource(TDMR.strings.browser_open_page))
            assertSame(secondView, browser.visible(secondId))
            advance(secondView)
            browser.completed(second, "keep:41")
        } finally {
            browser.unload(firstId)
            browser.unload(secondId)
            browser.finish(activity)
        }
    }

    @Test
    fun cancellingPendingShowRevokesItsTokenAndRemovesItsTab(): Unit = runBlocking {
        val id = "browser-cancel.test"
        val activity = browser.launch()
        try {
            browser.load(id)
            val call = chapter(id)
            val page = browser.pending(id)
            call.cancelAndJoin()
            await("Cancellation removes pending show and page") { sessions.none { it.pluginId == id } }
            instrumentation.runOnMainSync {
                assertNull(PluginWebViewSessions.attach(page.id, activity, page.showRequestToken))
            }
            browser.tabs()
            await("Cancelled tab is absent from the list") {
                DevToolsLiteUi.semantics().none { DevToolsLiteUi.matches(it, id) }
            }
        } finally {
            browser.unload(id)
            browser.finish(activity)
        }
    }

    @Test
    fun manuallyOpenedHiddenPageSurvivesLeavingBrowserUntilRunCompletes(): Unit = runBlocking {
        val id = "browser-manual.test"
        var activity = browser.launch()
        try {
            browser.load(id)
            val call = chapter(id, "/manual")
            await("V3 page starts hidden without requesting presentation") {
                sessions.any { it.pluginId == id && !it.loading && it.showRequestToken == null }
            }
            browser.select(id)
            assertFalse(sessions.single { it.pluginId == id }.visible)
            DevToolsLiteUi.click(context.stringResource(TDMR.strings.browser_open_page))
            val view = browser.visible(id)
            evaluate(view, "document.querySelector('input').value='retained'")
            DevToolsLiteUi.click(context.stringResource(TDMR.strings.browser_close))
            await("Leaving Browser detaches without ending the run") {
                activity.isFinishing && sessions.singleOrNull { it.pluginId == id }?.visible == false
            }
            assertFalse(call.isCompleted)
            instrumentation.runOnMainSync { assertNull(view.parent) }
            activity = browser.launch()
            browser.select(id)
            DevToolsLiteUi.click(context.stringResource(TDMR.strings.browser_open_page))
            assertSame(view, browser.visible(id))
            advance(view)
            browser.completed(call, "retained:41")
            await("Completed manual page is removed") { sessions.none { it.pluginId == id } }
        } finally {
            browser.unload(id)
            browser.finish(activity)
        }
    }
}
