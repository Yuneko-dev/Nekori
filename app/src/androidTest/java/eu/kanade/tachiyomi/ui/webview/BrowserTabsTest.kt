package eu.kanade.tachiyomi.ui.webview

import android.content.pm.ActivityInfo
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class BrowserTabsTest {
    @Test
    fun rejectedInputStaysEditableWithoutResizingTheAddressField() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/one")).use { browser ->
                val page = browser.page("/one")
                val label = browser.label(TDMR.strings.browser_address)
                fun field() = browser.ui.semantics().single { browser.ui.matches(it, label) }

                browser.click(TDMR.strings.browser_address)
                browser.ui.await("Editing address") { field().config.getOrNull(SemanticsProperties.Focused) == true }
                var height = 0f
                browser.instrumentation.runOnMainSync { height = field().boundsInWindow.height }
                val input = "https://user:pass@example.com"
                browser.navigate(input)
                browser.instrumentation.waitForIdleSync()
                browser.instrumentation.runOnMainSync {
                    val address = field()
                    assertEquals(height, address.boundsInWindow.height)
                    assertEquals(input, address.config[SemanticsProperties.EditableText].text)
                    assertFalse(address.config.contains(SemanticsProperties.Error))
                }
                browser.click(MR.strings.action_cancel)
                assertSame(page, browser.page("/one"))
            }
        }
    }

    @Test
    fun editingSelectsTheEntireLongUrlAndCancelLeavesThePageIntact() {
        BrowserTestPages().use { pages ->
            val path = "/book/" + "a".repeat(512)
            val url = pages.url(path)
            BrowserTestUi(url).use { browser ->
                val page = browser.page(path)
                browser.click(TDMR.strings.browser_address)
                browser.ui.await("Complete address selected") {
                    browser.ui.semantics().any {
                        val text = it.config.getOrNull(SemanticsProperties.EditableText)?.text
                        val selection = it.config.getOrNull(SemanticsProperties.TextSelectionRange)
                        text == url && selection?.min == 0 && selection.max == url.length
                    }
                }
                browser.click(TDMR.strings.browser_clear_address)
                browser.ui.await("Address cleared") {
                    browser.ui.semantics().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "" }
                }
                browser.click(MR.strings.action_cancel)
                assertSame(page, browser.page(path))
                assertEquals(1, pages.requests(path).size)
            }
        }
    }

    @Test
    fun tabsKeepLiveDocumentsAcrossRotationAndBackAndCloseTogether() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/one")).use { browser ->
                val one = browser.page("/one")
                browser.evaluate(one, "document.getElementById('draft').value='retained'")
                browser.click(TDMR.strings.browser_new_tab)
                browser.navigate(pages.url("/two"))
                val two = browser.page("/two")
                browser.tap(two, "next")
                browser.page("/next")
                browser.back()
                assertSame(two, browser.page("/two"))
                browser.click(TDMR.strings.browser_new_tab)
                browser.navigate(pages.url("/three"))
                val three = browser.page("/three")
                browser.tap(three, "popup")
                val child = browser.page("/child")
                browser.evaluate(child, "window.rotationProbe=42")

                browser.instrumentation.runOnMainSync {
                    browser.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                browser.ui.await("Browser landscape") {
                    val decor = browser.activity.window.decorView
                    decor.width > decor.height
                }
                assertSame(child, browser.page("/child"))
                assertEquals("42", browser.evaluate(child, "window.rotationProbe"))
                browser.instrumentation.runOnMainSync {
                    browser.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                browser.ui.await("Browser portrait") {
                    val decor = browser.activity.window.decorView
                    decor.height > decor.width
                }

                browser.select("Browser /one", 3)
                assertSame(one, browser.page("/one"))
                assertEquals("retained", browser.string(one, "document.getElementById('draft').value"))
                browser.select("Browser /child", 3)
                assertSame(child, browser.page("/child"))
                browser.back()
                assertSame(three, browser.page("/three"))
                assertFalse(browser.activity.isFinishing)

                // Closing an unselected tab must not close or reload the selected document.
                browser.tabs(3)
                browser.closeTab("Browser /one")
                browser.click(MR.strings.action_close)
                browser.assertAttached(three)
                assertEquals(1, pages.requests("/one").size)
                browser.ui.await("Closed tab detached") { !one.isAttachedToWindow }

                browser.evaluate(three, "window.browserTick=setInterval(()=>fetch('/tick'),50)")
                browser.ui.await("Live browser document runs timers") { pages.requests("/tick").size >= 2 }
                browser.back()
                browser.click(MR.strings.action_cancel)
                browser.assertAttached(three)
                assertFalse(browser.activity.isFinishing)
                browser.click(TDMR.strings.browser_close)
                browser.click(MR.strings.action_close)
                browser.ui.await("Browser closes every user window") {
                    browser.activity.isDestroyed && listOf(one, two, three, child).none { it.isAttachedToWindow }
                }
                // Allow already-dispatched requests to drain, then observe that document timers stopped.
                SystemClock.sleep(300)
                val stoppedAt = pages.requests("/tick").size
                SystemClock.sleep(300)
                assertEquals("Closed Browser must stop live document work", stoppedAt, pages.requests("/tick").size)
            }
        }
    }
}
