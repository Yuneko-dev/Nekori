package eu.kanade.tachiyomi.ui.webview

import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import eu.kanade.presentation.webview.BrowserAdBlock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class BrowserPendingNavigationTest {
    @Test
    fun closingPopupAndTurningOffFiltersReleasesOnlyLatestLiveTargets() = runBlocking {
        // Hold the existing cold-start barrier. The Activity is destroyed before release:
        // no filter download, filesystem changes, or timing assumption about Internet requests.
        val type = BrowserAdBlock::class.java
        val mutex = type.getDeclaredField("preparation").apply { isAccessible = true }.get(null) as Mutex
        val ready = type.getDeclaredField("ready").apply { isAccessible = true }
        mutex.withLock {
            val wasReady = ready.getBoolean(null)
            ready.setBoolean(null, false)
            try {
                BrowserTestPages().use { pages ->
                    BrowserTestUi(pages.url("/parent")).use { browser ->
                        val parent = browser.page("/parent")
                        browser.tap(parent, "popup")
                        browser.page("/child")
                        browser.instrumentation.runOnMainSync {
                            val model = ViewModelProvider(browser.activity)[WebViewViewModel::class.java]
                            val tab = requireNotNull(model.current)
                            model.changeAdBlock(true)
                            model.navigate(tab, pages.url("/wrong"))
                            assertEquals(pages.url("/wrong"), tab.pendingUrl)
                            browser.activity.onBackPressedDispatcher.onBackPressed()
                            model.changeAdBlock(false)
                            assertNull(tab.pendingUrl)
                            assertSame(parent, tab.window?.view)
                            assertEquals(pages.url("/parent"), tab.window?.url)

                            model.changeAdBlock(true)
                            val closed = model.newTab(pages.url("/closed"), background = true)
                            model.close(closed.id)
                            val blank = model.newTab(pages.url("/old"))
                            model.navigate(blank, pages.url("/latest"), "older submission")
                            model.navigate(blank, pages.url("/latest"), "latest submission")
                            assertNull(blank.window)
                            model.changeAdBlock(false)
                            assertNull(blank.pendingUrl)
                            assertEquals("latest submission", blank.window?.title)
                        }
                        browser.page("/latest")
                        assertEquals(1, pages.requests("/latest").size)
                        listOf("/wrong", "/old", "/closed").forEach { assertEquals(0, pages.requests(it).size) }
                    }
                }
            } finally {
                ready.setBoolean(null, wasReady)
            }
        }
    }
}
