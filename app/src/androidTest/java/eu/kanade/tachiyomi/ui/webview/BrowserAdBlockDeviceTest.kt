package eu.kanade.tachiyomi.ui.webview

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.webview.BrowserAdBlock
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import tachiyomi.i18n.novel.TDMR
import java.nio.file.Files

class BrowserAdBlockDeviceTest {
    @Test
    fun filterAppliesToSubresourcesAndPopupButNeverMainFrame() {
        prepareFixtureFilters()
        BrowserTestPages().use { pages ->
            BrowserTestUi(pages.url("/nekori-fixture-ads/main"), adBlock = true).use { browser ->
                val view = browser.page("/nekori-fixture-ads/main")
                val request = """
                    window.done = null;
                    Promise.all([
                      '/nekori-fixture-ads/banner.png', '/nekori-fixture-ads/allowed.png', '/chapter/12.png'
                    ].map(path => fetch(path).then(response => response.status)))
                      .then(status => window.done = status.join(','));
                """.trimIndent()
                browser.evaluate(view, request)
                browser.ui.awaitJs(view, "window.done === '204,200,200'")
                assertTrue(pages.requests("/nekori-fixture-ads/banner.png").isEmpty())
                assertEquals(1, pages.requests("/nekori-fixture-ads/allowed.png").size)
                assertEquals(1, pages.requests("/chapter/12.png").size)
                browser.tap(view, "popup")
                val child = browser.page("/child")
                browser.evaluate(child, request)
                browser.ui.awaitJs(child, "window.done === '204,200,200'")
                browser.toggle(TDMR.strings.browser_ad_block)
                browser.evaluate(child, request)
                browser.ui.awaitJs(child, "window.done === '200,200,200'")
                browser.back()
                browser.assertAttached(view)
                browser.evaluate(view, request)
                browser.ui.awaitJs(view, "window.done === '200,200,200'")
                assertEquals(2, pages.requests("/nekori-fixture-ads/banner.png").size)
                assertEquals(4, pages.requests("/nekori-fixture-ads/allowed.png").size)
                assertEquals(4, pages.requests("/chapter/12.png").size)
            }
        }
    }

    // Run in a fresh QA instrumentation process: the native engine lives until process exit.
    private fun prepareFixtureFilters() {
        val target = DevToolsLiteUi.instrumentation.targetContext
        assumeTrue(
            "Browser filter fixture requires the isolated webviewcheck or upstreamqa app",
            target.packageName == "app.yuneko.nekori.dev.webviewcheck" ||
                target.packageName == "app.yuneko.nekori.dev.upstreamqa",
        )
        val name = javaClass.name
        val selector = InstrumentationRegistry.getArguments().getString("class")
        assumeTrue(
            "Run this class alone with -e class $name so it owns the native filter engine",
            selector == name || selector == "$name#filterAppliesToSubresourcesAndPopupButNeverMainFrame",
        )
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "adblock-fixture-").toFile()
        try {
            val dir = root.resolve("browser-adblock")
            check(dir.mkdir())
            dir.resolve("easylist.txt").writeText("[Adblock Plus 2.0]\n/nekori-fixture-ads/*\n")
            dir.resolve("abpvn.txt").writeText("[Adblock Plus 2.0]\n@@/nekori-fixture-ads/allowed.png|\n")
            val context = object : ContextWrapper(target) {
                override fun getNoBackupFilesDir() = root
            }
            runBlocking { BrowserAdBlock.prepare(context, target.appGraph.networkHelper.client, this) }
        } finally {
            check(root.deleteRecursively())
        }
    }
}
