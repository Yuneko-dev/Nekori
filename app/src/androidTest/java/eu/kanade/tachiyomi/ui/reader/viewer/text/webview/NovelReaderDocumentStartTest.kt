package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Authored native acceptance; never substituted by JVM fake-handler or desktop browser evidence. */
@RunWith(AndroidJUnit4::class)
class NovelReaderDocumentStartTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var webView: WebView
    private lateinit var owner: NovelReaderDocumentStartScript

    @Test
    fun trueDocumentStartPrecedesSourceCodeIsMainFrameOnlyAndIsRemovedForReplacement() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
        assumeTrue(NovelReaderProtocol.supportsVersion(WebViewCompat.getCurrentWebViewPackage(context)?.versionName))
        try {
            instrumentation.runOnMainSync {
                webView = WebView(context)
                webView.settings.javaScriptEnabled = true
                owner = NovelReaderDocumentStartScript(webView)
            }
            load(
                "https://source.example/book/chapter",
                "<script>window.sourceSawEarly = window.early === 1;</script>" +
                    "<iframe srcdoc=\"<p>same-origin child</p>\"></iframe>",
                "window.early = (window.early || 0) + 1; window.startSawReader = !!window.nekori;",
            )
            assertEquals("true", evaluate("window.sourceSawEarly"))
            assertEquals("false", evaluate("window.startSawReader"))
            assertEquals("true", evaluate("document.querySelector('iframe').contentWindow.early === undefined"))

            // A DOM append is not a new document and never calls the native registration owner.
            evaluate("document.body.appendChild(document.createElement('p')).textContent = 'appended chapter'")
            assertEquals("1", evaluate("window.early"))

            load("https://source.example/book/reload", "<p>fresh chapter document</p>", "window.early = 2;")
            assertEquals("2", evaluate("window.early"))
            load("https://source.example/book/error", "<p>error/skeleton document</p>", null)
            assertEquals("true", evaluate("window.early === undefined"))
        } finally {
            instrumentation.runOnMainSync {
                if (::owner.isInitialized) owner.clear()
                if (::webView.isInitialized) {
                    webView.stopLoading()
                    webView.destroy()
                }
            }
        }
    }

    private fun load(base: String, html: String, script: String?) {
        val loaded = CountDownLatch(1)
        instrumentation.runOnMainSync {
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    loaded.countDown()
                }
            }
            val policy = NovelReaderDocumentPolicy.prepare(
                base,
                ChapterContentPolicy(injectDocumentStartJavaScript = script),
                { true },
            )
            owner.replaceForDocument(policy)
            webView.loadDataWithBaseURL(base, html, "text/html", "UTF-8", null)
        }
        assertTrue("chapter fixture did not load", loaded.await(15, TimeUnit.SECONDS))
    }

    private fun evaluate(script: String): String {
        val done = CountDownLatch(1)
        val result = AtomicReference<String>()
        instrumentation.runOnMainSync {
            webView.evaluateJavascript(script) {
                result.set(it)
                done.countDown()
            }
        }
        assertTrue("document-start fixture evaluation timed out", done.await(5, TimeUnit.SECONDS))
        return requireNotNull(result.get())
    }
}
