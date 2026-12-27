package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class NovelReaderQueueTimeoutTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var bridge: NovelReaderBridge
    private lateinit var view: WebView

    @Test
    fun expiredQueuedEditDoesNotReachTheReadyReader() {
        val context = instrumentation.targetContext
        val assets = NovelWebViewAssetLoader(context.assets)
        val base = "https://reader.example/novel"
        val ready = CountDownLatch(1)
        val expired = CountDownLatch(1)
        val expiredCalls = AtomicInteger()
        val elapsed = AtomicLong()
        val expiredResult = AtomicReference<String?>()
        lateinit var documentId: String
        try {
            onMain("create WebView") {
                view = WebView(context)
                view.settings.javaScriptEnabled = true
                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest,
                    ): WebResourceResponse? = assets.intercept(request.url.toString())
                }
            }
            onMain("begin document and enqueue edit") {
                bridge = NovelReaderBridge(view, ready::countDown, { _, _ -> }, { _, _, reply -> reply(null) }, {})
                documentId = bridge.beginDocument(base, listOf(101L, 102L))
                val start = SystemClock.elapsedRealtime()
                bridge.execute(ReaderCommand("edit.enter")) {
                    elapsed.set(SystemClock.elapsedRealtime() - start)
                    expiredResult.set(it)
                    expiredCalls.incrementAndGet()
                    expired.countDown()
                }
            }
            // No runtime has loaded: wait for the real native request deadline, not a synthetic cancel.
            checkpoint("awaiting real 15s timeout")
            assertTrue("callback did not expire", expired.await(25, TimeUnit.SECONDS))
            checkpoint("expired callback after ${elapsed.get()} ms; calls=${expiredCalls.get()}")
            assertTrue("callback expired before actual request deadline", elapsed.get() >= 15_000)
            assertNull(expiredResult.get())
            assertEquals(1L, ready.count)
            val html = NovelReaderRuntimeHtmlFixture.build(documentId, "101", "102", "Reader timeout fixture")
            onMain("load packaged runtime") { view.loadDataWithBaseURL(base, html, "text/html", "UTF-8", null) }
            checkpoint("awaiting packaged runtime ready")
            assertTrue("packaged reader did not become ready", ready.await(15, TimeUnit.SECONDS))

            // A fresh command response is the round-trip barrier after the ready queue flush.
            assertNotNull("selection.read round trip did not succeed", command("selection.read"))
            val afterTimeout = editableChapters()
            checkpoint("expired edit: editable chapters=$afterTimeout")
            assertEquals("an expired edit must not change the DOM", "0", afterTimeout)
            assertEquals("true", command("edit.enter"))
            val afterFreshEdit = editableChapters()
            checkpoint("fresh edit: editable chapters=$afterFreshEdit")
            assertEquals("a fresh edit must affect both fixture chapters", "2", afterFreshEdit)
            command("edit.discard")
            assertEquals("0", editableChapters())
            assertEquals("expired callback ran more than once", 1, expiredCalls.get())
        } finally {
            onMain("cleanup fixture") {
                if (::bridge.isInitialized) bridge.endDocument()
                if (::view.isInitialized) {
                    view.stopLoading()
                    view.destroy()
                }
            }
        }
    }

    private fun command(method: String): String? {
        val done = CountDownLatch(1)
        val result = AtomicReference<String?>()
        onMain("dispatch $method") {
            bridge.execute(ReaderCommand(method)) {
                result.set(it)
                done.countDown()
            }
        }
        assertTrue("no response to $method", done.await(10, TimeUnit.SECONDS))
        return result.get()
    }

    private fun editableChapters(): String {
        val done = CountDownLatch(1)
        val result = AtomicReference<String>()
        onMain("query editable chapters") {
            view.evaluateJavascript("document.querySelectorAll('nekori-chapter[contenteditable=true]').length") {
                result.set(it)
                done.countDown()
            }
        }
        assertTrue("no DOM result", done.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    private fun checkpoint(stage: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("nekori_reader_queue_timeout", stage) })
    }

    /** Keep native WebView calls on the UI thread without an unbounded instrumentation wait. */
    private fun onMain(stage: String, action: () -> Unit) {
        checkpoint("start: $stage")
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        assertTrue(
            "could not post $stage",
            Handler(Looper.getMainLooper()).post {
                try {
                    action()
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    finished.countDown()
                }
            },
        )
        assertTrue("main thread did not finish $stage", finished.await(12, TimeUnit.SECONDS))
        failure.get()?.let { throw it }
        checkpoint("finished: $stage")
    }
}
