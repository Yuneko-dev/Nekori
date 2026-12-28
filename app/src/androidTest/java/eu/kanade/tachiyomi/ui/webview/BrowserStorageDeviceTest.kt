package eu.kanade.tachiyomi.ui.webview

import androidx.test.filters.SdkSuppress
import eu.kanade.presentation.webview.BrowserStorage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@SdkSuppress(minSdkVersion = 29)
class BrowserStorageDeviceTest {
    @Test
    fun changedDocumentsAndForeignOriginsCannotSaveToTheLaunchingSource() {
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/login")).use { browser ->
                val view = browser.page("/login")
                val results = mutableListOf<JSONObject>()
                val storage = BrowserStorage(view, pages.origin) { results.add(JSONObject(it)) }
                fun capture(invalidate: Boolean = false) {
                    val finished = CountDownLatch(1)
                    browser.instrumentation.runOnMainSync {
                        storage.capture(finished::countDown)
                        if (invalidate) storage.invalidate()
                    }
                    assertTrue(finished.await(5, TimeUnit.SECONDS))
                }

                browser.evaluate(view, "localStorage.setItem('hello', 'one')")
                capture(invalidate = true)
                assertTrue(results.isEmpty())
                capture()
                assertEquals("one", results.single().getJSONObject("localStorage").getString("hello"))
                assertEquals(0, results.single().getJSONObject("sessionStorage").length())

                BrowserTestPages().use { foreign ->
                    browser.navigate(foreign.url("/elsewhere"))
                    browser.page("/elsewhere")
                    browser.evaluate(view, "localStorage.setItem('hello', 'other')")
                    capture()
                    assertEquals(1, results.size)
                }
                browser.navigate(pages.url("/return"))
                browser.page("/return")
                browser.evaluate(view, "localStorage.clear()")
                capture()
                assertEquals(2, results.size)
                assertEquals(0, results.last().getJSONObject("localStorage").length())
            }
        }
    }
}
