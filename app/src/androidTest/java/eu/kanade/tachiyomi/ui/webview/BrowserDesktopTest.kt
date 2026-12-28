package eu.kanade.tachiyomi.ui.webview

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.webkit.WebViewFeature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.i18n.novel.TDMR

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class BrowserDesktopTest {
    @Test
    fun desktopIdentityAndViewportFollowTheTabAndRestoreToMobile() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/desktop")).use { browser ->
                val root = browser.page("/desktop")
                val mobileAgent = browser.string(root, "navigator.userAgent")
                val mobileHints = browser.evaluate(root, "navigator.userAgentData?.mobile")
                val mobileWidth = browser.evaluate(root, "innerWidth").toInt()
                assertIdentity(browser, root, desktop = false, mobileAgent = mobileAgent)
                browser.toggle(TDMR.strings.browser_desktop_site)
                browser.ui.awaitJs(
                    root,
                    "window.pageReady && receivedUserAgent === navigator.userAgent && innerWidth >= 980",
                )
                assertIdentity(browser, root, desktop = true, mobileAgent = mobileAgent)
                assertEquals("200px", browser.string(root, "getComputedStyle(document.getElementById('layout')).width"))
                assertEquals("Desktop toggle must issue one GET", 2, pages.requests("/desktop").size)

                browser.tap(root, "next")
                val next = browser.page("/next")
                assertIdentity(browser, next, desktop = true, mobileAgent = mobileAgent)
                browser.tap(next, "popup")
                val child = browser.page("/child")
                assertIdentity(browser, child, desktop = true, mobileAgent = mobileAgent)

                browser.click(TDMR.strings.browser_new_tab)
                browser.navigate(pages.url("/mobile"))
                val mobile = browser.page("/mobile")
                assertIdentity(browser, mobile, desktop = false, mobileAgent = mobileAgent)
                browser.select("Browser /child", 2)
                browser.assertAttached(child)
                browser.back()
                browser.assertAttached(next)
                browser.toggle(TDMR.strings.browser_desktop_site)
                browser.ui.awaitJs(
                    next,
                    "window.pageReady && receivedUserAgent === navigator.userAgent && " +
                        "navigator.userAgent === ${org.json.JSONObject.quote(
                            mobileAgent,
                        )} && innerWidth === $mobileWidth",
                )
                assertIdentity(browser, next, desktop = false, mobileAgent = mobileAgent)
                assertEquals(mobileHints, browser.evaluate(next, "navigator.userAgentData?.mobile"))
                assertEquals(mobileWidth, browser.evaluate(next, "innerWidth").toInt())
            }
        }
    }

    @Test
    fun changingDesktopAfterPostUsesGetWithoutReplayingTheForm() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent")).use { browser ->
                browser.tap(browser.page("/parent"), "post")
                val posted = browser.page("/posted")
                assertEquals("POST", browser.string(posted, "receivedMethod"))
                browser.toggle(TDMR.strings.browser_desktop_site)
                browser.ui.awaitJs(posted, "window.pageReady && receivedMethod === 'GET'")
                assertEquals(listOf("POST", "GET"), pages.requests("/posted").map { it.method })
            }
        }
    }

    private fun assertIdentity(browser: BrowserTestUi, view: WebView, desktop: Boolean, mobileAgent: String) {
        assertEquals(browser.string(view, "navigator.userAgent"), browser.string(view, "receivedUserAgent"))
        val agent = browser.string(view, "navigator.userAgent")
        if (desktop) {
            assertTrue(agent, agent.contains("X11; Linux x86_64"))
            assertFalse(agent, agent.contains(" Mobile "))
            browser.ui.awaitJs(view, "innerWidth >= 980")
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                assertEquals("false", browser.evaluate(view, "navigator.userAgentData.mobile"))
                assertEquals("Linux", browser.string(view, "navigator.userAgentData.platform"))
            }
        } else {
            assertEquals(mobileAgent, agent)
        }
    }
}
