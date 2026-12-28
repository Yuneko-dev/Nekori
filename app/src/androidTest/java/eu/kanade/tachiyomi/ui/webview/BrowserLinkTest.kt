package eu.kanade.tachiyomi.ui.webview

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class BrowserLinkTest {
    @Test
    fun longPressLinkOpensBackgroundAndForegroundTabsWithoutNavigatingOriginal() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/parent")).use { browser ->
                val parent = browser.page("/parent")
                browser.evaluate(parent, "document.getElementById('draft').value='retained'")
                browser.tap(parent, "next", longPress = true)
                listOf(
                    TDMR.strings.browser_open_new_tab,
                    TDMR.strings.browser_open_background_tab,
                    MR.strings.action_copy_link,
                    MR.strings.action_share,
                ).forEach { resource ->
                    browser.ui.await("Link action: ${browser.label(resource)}") {
                        browser.ui.semantics().any { browser.ui.matches(it, browser.label(resource)) }
                    }
                }
                assertEquals(0, pages.requests("/next").size)
                browser.click(TDMR.strings.browser_open_background_tab)
                browser.ui.await("Link sheet dismissed") {
                    browser.ui.semantics().none {
                        browser.ui.matches(it, browser.label(TDMR.strings.browser_open_background_tab))
                    }
                }
                assertSame(parent, browser.page("/parent"))
                assertEquals("retained", browser.string(parent, "document.getElementById('draft').value"))

                browser.select("Browser /next", 2)
                val background = browser.page("/next")
                browser.select("Browser /parent", 2)
                assertSame(parent, browser.page("/parent"))
                browser.tap(parent, "next", longPress = true)
                browser.click(TDMR.strings.browser_open_new_tab)
                val foreground = browser.page("/next")
                assertNotSame(background, foreground)
                assertEquals(2, pages.requests("/next").size)
                browser.select("Browser /parent", 3)
                assertSame(parent, browser.page("/parent"))
                assertEquals("retained", browser.string(parent, "document.getElementById('draft').value"))
                assertEquals(1, pages.requests("/parent").size)
            }
        }
    }
}
