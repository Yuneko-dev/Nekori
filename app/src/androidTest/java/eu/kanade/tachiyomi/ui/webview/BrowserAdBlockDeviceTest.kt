package eu.kanade.tachiyomi.ui.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.i18n.novel.TDMR

/** Both paths share a host. Only the ABPVN subresource should disappear from server traffic. */
class BrowserAdBlockDeviceTest {
    @Test
    fun filterAppliesToSubresourcesAndPopupButNeverMainFrame() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/quangcao/main"), adBlock = true).use { browser ->
                val view = browser.page("/quangcao/main")
                val request = """
                    window.done = null;
                    Promise.all(['/quangcao/banner.png','/chapter/12.png'].map(
                      path => fetch(path).then(response => response.status)
                    )).then(status => window.done = status.join(','));
                """.trimIndent()
                browser.evaluate(view, request)
                browser.ui.awaitJs(view, "window.done === '204,200'")
                assertTrue(pages.requests("/quangcao/banner.png").isEmpty())
                assertEquals(1, pages.requests("/chapter/12.png").size)
                browser.tap(view, "popup")
                val child = browser.page("/child")
                browser.evaluate(child, request)
                browser.ui.awaitJs(child, "window.done === '204,200'")
                browser.toggle(TDMR.strings.browser_ad_block)
                browser.evaluate(child, request)
                browser.ui.awaitJs(child, "window.done === '200,200'")
                browser.back()
                browser.assertAttached(view)
                browser.evaluate(view, request)
                browser.ui.awaitJs(view, "window.done === '200,200'")
                assertEquals(2, pages.requests("/quangcao/banner.png").size)
                assertEquals(4, pages.requests("/chapter/12.png").size)
            }
        }
    }
}
