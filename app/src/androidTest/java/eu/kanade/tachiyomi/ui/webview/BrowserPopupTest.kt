package eu.kanade.tachiyomi.ui.webview

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.i18n.novel.TDMR

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class BrowserPopupTest {
    @Test
    fun strictOffKeepsGesturePopupTransportAndPostBody() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent")).use { browser ->
                val parent = browser.page("/parent")
                assertEquals("null", browser.evaluate(parent, "window.open('/unrequested')"))
                browser.tap(parent, "popup")
                val child = browser.page("/child")
                assertEquals("true", browser.evaluate(child, "window.opener !== null"))
                browser.back()
                assertSame(parent, browser.page("/parent"))
                browser.tap(parent, "post")
                browser.page("/posted")
                val post = pages.requests("/posted").single()
                assertEquals("POST", post.method)
                assertEquals("token=original-post", post.body)
                browser.back()
                assertSame(parent, browser.page("/parent"))
                assertFalse(browser.activity.isFinishing)
                assertEquals(0, pages.requests("/unrequested").size)
            }
        }
    }

    @Test
    fun closingBackgroundPopupKeepsForegroundDocument() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent")).use { browser ->
                val parent = browser.page("/parent")
                browser.tap(parent, "popup")
                val middle = browser.page("/child")
                browser.evaluate(middle, "document.getElementById('popup').onclick=()=>window.open('/top')")
                browser.tap(middle, "popup")
                val top = browser.page("/top")
                browser.evaluate(top, "document.getElementById('draft').value='unsaved'; window.opener.close()")
                browser.ui.awaitJs(top, "window.opener === null || window.opener.closed")
                assertSame(top, browser.page("/top"))
                assertEquals("unsaved", browser.string(top, "document.getElementById('draft').value"))
                browser.evaluate(top, "window.close()")
                assertSame(parent, browser.page("/parent"))
                assertEquals(1, pages.requests("/top").size)
            }
        }
    }

    @Test
    fun strictRequiresDecisionAndOpensOnlyTheDisplayedDestinationOnce() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent"), strict = true).use { browser ->
                val parent = browser.page("/parent")
                browser.tap(parent, "link")
                browser.awaitProposal()
                assertEquals(0, pages.requests("/child").size)
                browser.assertAttached(parent)
                browser.click(TDMR.strings.browser_deny)
                browser.awaitNoProposal()

                browser.tap(parent, "race")
                browser.awaitProposal()
                assertEquals(0, pages.requests("/first").size)
                assertEquals(0, pages.requests("/second").size)
                browser.click(TDMR.strings.action_open_external_link)
                val child = browser.page("/first")
                assertEquals("true", browser.evaluate(child, "window.opener === null"))
                assertEquals(1, pages.requests("/first").size)
                assertEquals(0, pages.requests("/second").size)
                browser.back()
                assertSame(parent, browser.page("/parent"))
                browser.assertNoProposal()
            }
        }
    }

    @Test
    fun strictRejectsPostAndIframeWindowsWithoutOfferingToReplayThem() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent"), strict = true).use { browser ->
                val parent = browser.page("/parent")
                browser.tap(parent, "post")
                browser.ui.awaitJs(parent, "window.postAttempted === true")
                assertSame(parent, browser.page("/parent"))
                browser.assertNoProposal()
                assertEquals(0, pages.requests("/posted").size)

                browser.ui.awaitJs(parent, "document.getElementById('frame').contentWindow.pageReady === true")
                browser.evaluate(
                    parent,
                    "document.getElementById('frame').contentDocument.getElementById('link')" +
                        ".scrollIntoView({block:'center'})",
                )
                browser.ui.tap(parent, "document.getElementById('frame').contentDocument.getElementById('link')")
                browser.ui.awaitJs(parent, "document.getElementById('frame').contentWindow.linkAttempted === true")
                browser.assertNoProposal()
                browser.assertAttached(parent)
                assertEquals(0, pages.requests("/child").size)
            }
        }
    }

    @Test
    fun navigationInvalidatesProposalAndDisablingStrictRestoresTheLivePage() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent"), strict = true).use { browser ->
                val parent = browser.page("/parent")
                browser.tap(parent, "navigate")
                browser.awaitProposal()
                val next = browser.page("/next")
                browser.awaitNoProposal()
                assertEquals(0, pages.requests("/child").size)
                browser.toggle(TDMR.strings.browser_strict_mode)
                browser.ui.awaitJs(next, "!window.__nekoriPopupStrict")
                browser.tap(next, "popup")
                val child = browser.page("/child")
                assertEquals("true", browser.evaluate(child, "window.opener !== null"))
                browser.back()
                assertSame(next, browser.page("/next"))
                browser.assertNoProposal()
            }
        }
    }
}
