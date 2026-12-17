package eu.kanade.tachiyomi.jsruntime

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    shadows = [
        PluginWebViewOriginSecurityTest.ShadowWebViewFeature::class,
        PluginWebViewOriginSecurityTest.ShadowWebViewCompat::class,
    ],
)
class PluginWebViewOriginSecurityTest {

    @Before
    fun resetShadows() {
        ShadowWebViewFeature.supported = true
        ShadowWebViewCompat.reset()
    }

    @After
    fun tearDownShadows() {
        ShadowWebViewCompat.reset()
    }

    @Test
    fun `normalizes HTTP and HTTPS origins with default ports IPv6 and rejects invalid inputs`() {
        assertEquals("https://example.com", PluginWebViewPage.normalizeOrigin("https://Example.COM:443/path"))
        assertEquals("http://example.com", PluginWebViewPage.normalizeOrigin("http://example.com:80"))
        assertEquals("https://example.com:8443", PluginWebViewPage.normalizeOrigin("https://example.com:8443"))
        assertNotEquals(
            PluginWebViewPage.normalizeOrigin("https://example.com:8443"),
            PluginWebViewPage.normalizeOrigin("https://example.com"),
        )
        assertEquals("http://example.com:443", PluginWebViewPage.normalizeOrigin("http://example.com:443"))
        assertEquals("https://example.com:80", PluginWebViewPage.normalizeOrigin("https://example.com:80"))
        assertEquals("https://[::1]", PluginWebViewPage.normalizeOrigin("https://[::1]:443/chapters"))
        assertEquals("https://[2001:db8::1]:8443", PluginWebViewPage.normalizeOrigin("https://[2001:DB8::1]:8443/book"))
        assertEquals(
            "https://example.com",
            PluginWebViewPage.normalizeOrigin(Uri.parse("https://Example.COM:443/search?q=hello world&a=[1]")),
        )

        for (invalid in listOf(
            "",
            "   ",
            "ftp://example.com",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "about:blank",
            "https://user:pass@example.com",
            "https://@example.com",
            "https://*.example.com",
            "https://example.com\\evil.com",
            "https://example.com:0",
            "https://example.com:65536",
            "https://example.com:",
            " https://example.com",
            "https://example.com\n",
        )) {
            assertNull(PluginWebViewPage.normalizeOrigin(invalid), "Expected rejection for: $invalid")
        }
        assertNull(PluginWebViewPage.normalizeOrigin(Uri.parse("null")))
        assertNull(PluginWebViewPage.normalizeOrigin(Uri.parse("https://user:pass@example.com/a")))
    }

    @Test
    fun `rejects invalid allowedOrigin instead of falling back to wildcard`() {
        val context = RuntimeEnvironment.getApplication()
        for (bad in listOf("", "   ", "ftp://example.com", "https://user:pass@example.com", "https://*.example.com")) {
            assertThrows(IllegalArgumentException::class.java) {
                PluginWebViewPage(context, "bootstrap();", "TestUA", allowedOrigin = bad) { _, _ -> }
            }
        }
        assertNull(ShadowWebViewCompat.lastWebView)
        assertTrue(ShadowWebViewCompat.documentStartRegistrations.isEmpty())

        val backend = PluginWebViewBackend(context, { "TestUA" }) { _, _, _ -> }
        for ((index, badValue) in listOf<Any>(
            "",
            "   ",
            123,
            true,
            JSONObject(),
            JSONArray(),
            "https://user:pass@example.com",
        ).withIndex()) {
            assertThrows(IllegalArgumentException::class.java, {
                backend.open(
                    "bad-origin-$index",
                    JSONObject()
                        .put("bootstrap", "bootstrap();")
                        .put("allowedOrigin", badValue),
                )
            }, "Expected rejection for allowedOrigin=$badValue")
        }
        assertNull(ShadowWebViewCompat.lastWebView)
        assertTrue(ShadowWebViewCompat.documentStartRegistrations.isEmpty())
    }

    @Test
    fun `backend forwards allowedOrigin and scopes message listener bootstrap and init scripts`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val backend = PluginWebViewBackend(context, { "TestUA" }) { _, _, _ -> }
        try {
            backend.open(
                "scoped",
                JSONObject()
                    .put("bootstrap", "boot();")
                    .put("allowedOrigin", "https://Example.COM:443/novel"),
            )
            assertEquals(setOf("https://example.com"), ShadowWebViewCompat.lastMessageOrigins)
            assertEquals(1, ShadowWebViewCompat.documentStartRegistrations.size)
            assertEquals(setOf("https://example.com"), ShadowWebViewCompat.documentStartRegistrations[0].second)

            backend.command(
                "scoped",
                JSONObject()
                    .put("kind", "addInitScript")
                    .put("script", "window.init = 1;"),
            )
            assertEquals(2, ShadowWebViewCompat.documentStartRegistrations.size)
            assertEquals(setOf("https://example.com"), ShadowWebViewCompat.documentStartRegistrations[1].second)
        } finally {
            backend.close("scoped")
        }

        ShadowWebViewCompat.reset()
        try {
            backend.open(
                "unscoped",
                JSONObject()
                    .put("bootstrap", "boot();")
                    .put("allowedOrigin", JSONObject.NULL),
            )
            assertEquals(setOf("*"), ShadowWebViewCompat.lastMessageOrigins)
            assertEquals(setOf("*"), ShadowWebViewCompat.documentStartRegistrations[0].second)
        } finally {
            backend.close("unscoped")
        }
    }

    @Test
    fun `shouldOverrideUrlLoading blocks cross-origin and non-http main-frame navigation and fails pending load`() =
        runBlocking(Dispatchers.Unconfined) {
            val context = RuntimeEnvironment.getApplication()
            val page = PluginWebViewPage(
                context,
                "boot();",
                "TestUA",
                allowedOrigin = "https://example.com:443",
            ) { _, _ -> }
            try {
                val webView = requireNotNull(ShadowWebViewCompat.lastWebView)
                val client = Shadows.shadowOf(webView).webViewClient

                val pendingLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { page.command(loadCommand("https://example.com/start")) }
                }
                assertFalse(pendingLoad.isCompleted)

                assertFalse(
                    client.shouldOverrideUrlLoading(
                        webView,
                        fakeRequest("https://Example.COM:443/chapter/1", isMainFrame = true),
                    ),
                )
                assertFalse(
                    client.shouldOverrideUrlLoading(
                        webView,
                        fakeRequest("https://cdn.other.com/widget", isMainFrame = false),
                    ),
                )
                assertTrue(
                    client.shouldOverrideUrlLoading(
                        webView,
                        fakeRequest("intent://evil", isMainFrame = false),
                    ),
                )
                assertFalse(pendingLoad.isCompleted)

                assertTrue(
                    client.shouldOverrideUrlLoading(
                        webView,
                        fakeRequest("https://evil.com/phish", isMainFrame = true),
                    ),
                )
                val error = pendingLoad.await().exceptionOrNull()
                assertTrue(error is IllegalStateException)
                assertTrue(error?.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))

                val crossOriginLoadError = assertThrows(IllegalStateException::class.java) {
                    runBlocking { page.command(loadCommand("https://evil.com/direct")) }
                }
                assertTrue(crossOriginLoadError.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))

                val crossOriginHtmlError = assertThrows(IllegalStateException::class.java) {
                    runBlocking {
                        page.command(
                            JSONObject()
                                .put("kind", "loadHtml")
                                .put("html", "<p>hi</p>")
                                .put("baseURL", "https://evil.com/page")
                                .put("waitUntil", "domcontentloaded"),
                        )
                    }
                }
                assertTrue(crossOriginHtmlError.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))

                val secondLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { page.command(loadCommand("https://example.com/second")) }
                }
                assertTrue(
                    client.shouldOverrideUrlLoading(
                        webView,
                        fakeRequest("intent://launch", isMainFrame = true),
                    ),
                )
                val schemeError = secondLoad.await().exceptionOrNull()
                assertTrue(schemeError is IllegalStateException)
                assertTrue(schemeError?.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))
            } finally {
                page.close()
            }
        }

    @Test
    fun `shouldInterceptRequest blocks cross-origin main-frame off main thread with 403 and fails pending load`() =
        runBlocking(Dispatchers.Unconfined) {
            val context = RuntimeEnvironment.getApplication()
            val page = PluginWebViewPage(
                context,
                "boot();",
                "TestUA",
                allowedOrigin = "https://example.com",
            ) { _, _ -> }
            try {
                val webView = requireNotNull(ShadowWebViewCompat.lastWebView)
                val client = Shadows.shadowOf(webView).webViewClient

                val pendingLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { page.command(loadCommand("https://example.com/start")) }
                }
                assertFalse(pendingLoad.isCompleted)

                val sameOriginResponse = runOnBackgroundThread {
                    client.shouldInterceptRequest(
                        webView,
                        fakeRequest("https://Example.COM:443/next", isMainFrame = true),
                    )
                }
                assertNull(sameOriginResponse)

                val subResourceResponse = runOnBackgroundThread {
                    client.shouldInterceptRequest(
                        webView,
                        fakeRequest("https://cdn.other.com/script.js", isMainFrame = false),
                    )
                }
                assertNull(subResourceResponse)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertFalse(pendingLoad.isCompleted)

                val blockedResponse = runOnBackgroundThread {
                    client.shouldInterceptRequest(
                        webView,
                        fakeRequest("https://evil.com/redirect", isMainFrame = true),
                    )
                }
                assertNotNull(blockedResponse)
                assertEquals(403, blockedResponse?.statusCode)
                assertEquals("Blocked", blockedResponse?.reasonPhrase)
                assertEquals("text/plain", blockedResponse?.mimeType)
                assertEquals("UTF-8", blockedResponse?.encoding)

                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val error = pendingLoad.await().exceptionOrNull()
                assertTrue(error is IllegalStateException)
                assertTrue(error?.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))
            } finally {
                page.close()
            }
        }

    @Test
    fun `web message listener ignores mismatched sourceOrigin and accepts default-port equivalent origin`() =
        runBlocking(Dispatchers.Unconfined) {
            val context = RuntimeEnvironment.getApplication()
            val page = PluginWebViewPage(
                context,
                "boot();",
                "TestUA",
                allowedOrigin = "https://example.com",
            ) { _, _ -> }
            try {
                val webView = requireNotNull(ShadowWebViewCompat.lastWebView)
                val listener = requireNotNull(ShadowWebViewCompat.lastMessageListener)
                val replyProxy = DummyReplyProxy()

                val pendingLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(loadCommand("https://example.com/page"))
                }

                for (badOrigin in listOf(
                    "https://evil.com",
                    "https://example.com:8443",
                    "http://example.com",
                    "null",
                )) {
                    listener.onPostMessage(
                        webView,
                        WebMessageCompat("""{"kind":"boot","documentId":"doc-bad"}"""),
                        Uri.parse(badOrigin),
                        true,
                        replyProxy,
                    )
                    listener.onPostMessage(
                        webView,
                        WebMessageCompat("""{"kind":"domcontentloaded","documentId":"doc-bad"}"""),
                        Uri.parse(badOrigin),
                        true,
                        replyProxy,
                    )
                }
                assertFalse(pendingLoad.isCompleted)

                listener.onPostMessage(
                    webView,
                    WebMessageCompat("""{"kind":"boot","documentId":"doc-1"}"""),
                    Uri.parse("https://Example.COM:443"),
                    true,
                    replyProxy,
                )
                listener.onPostMessage(
                    webView,
                    WebMessageCompat("""{"kind":"domcontentloaded","documentId":"doc-1"}"""),
                    Uri.parse("https://Example.COM:443"),
                    true,
                    replyProxy,
                )
                assertEquals("""{"status":0}""", pendingLoad.await())

                val pendingEval = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        page.command(
                            JSONObject()
                                .put("kind", "evaluate")
                                .put("requestId", "req-1")
                                .put("script", "return 1;"),
                        )
                    }
                }
                val client = Shadows.shadowOf(webView).webViewClient
                val blocked = runOnBackgroundThread {
                    client.shouldInterceptRequest(
                        webView,
                        fakeRequest("https://evil.com/escape", isMainFrame = true),
                    )
                }
                assertEquals(403, blocked?.statusCode)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val evalError = pendingEval.await().exceptionOrNull()
                assertTrue(evalError is IllegalStateException)
                assertTrue(evalError?.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))
            } finally {
                page.close()
            }
        }

    @Test
    fun `blocked redirect followed by onPageStarted fails evaluate with WEBVIEW_NAVIGATION_BLOCKED`() =
        runBlocking(Dispatchers.Unconfined) {
            val context = RuntimeEnvironment.getApplication()
            val page = PluginWebViewPage(
                context,
                "boot();",
                "TestUA",
                allowedOrigin = "https://example.com",
            ) { _, _ -> }
            try {
                val webView = requireNotNull(ShadowWebViewCompat.lastWebView)
                val listener = requireNotNull(ShadowWebViewCompat.lastMessageListener)
                val client = Shadows.shadowOf(webView).webViewClient
                val replyProxy = DummyReplyProxy()

                val initialLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(loadCommand("https://example.com/start"))
                }
                completeDocument(listener, webView, replyProxy, "doc-1", "https://example.com")
                assertEquals("""{"status":0}""", initialLoad.await())

                val blocked = runOnBackgroundThread {
                    client.shouldInterceptRequest(
                        webView,
                        fakeRequest("https://evil.com/302", isMainFrame = true),
                    )
                }
                assertEquals(403, blocked?.statusCode)

                // Simulate onPageStarted retiring the document before the posted main-thread runnable fires.
                client.onPageStarted(webView, "https://evil.com/302", null)
                val immediateError = assertThrows(IllegalStateException::class.java) {
                    runBlocking { page.command(evaluateCommand("req-immediate")) }
                }
                assertTrue(immediateError.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))

                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val afterIdleError = assertThrows(IllegalStateException::class.java) {
                    runBlocking { page.command(evaluateCommand("req-after-idle")) }
                }
                assertTrue(afterIdleError.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))
            } finally {
                page.close()
            }
        }

    @Test
    fun `stale posted block from an earlier navigation epoch does not fail a newer valid load`() =
        runBlocking(Dispatchers.Unconfined) {
            val context = RuntimeEnvironment.getApplication()
            val page = PluginWebViewPage(
                context,
                "boot();",
                "TestUA",
                allowedOrigin = "https://example.com",
            ) { _, _ -> }
            try {
                val webView = requireNotNull(ShadowWebViewCompat.lastWebView)
                val listener = requireNotNull(ShadowWebViewCompat.lastMessageListener)
                val client = Shadows.shadowOf(webView).webViewClient
                val replyProxy = DummyReplyProxy()

                val firstLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(loadCommand("https://example.com/first"))
                }
                completeDocument(listener, webView, replyProxy, "doc-1", "https://example.com")
                assertEquals("""{"status":0}""", firstLoad.await())

                // Queue a cross-origin block on the main looper for epoch 1 without flushing yet.
                val blocked = runOnBackgroundThread {
                    client.shouldInterceptRequest(
                        webView,
                        fakeRequest("https://evil.com/stale", isMainFrame = true),
                    )
                }
                assertEquals(403, blocked?.statusCode)

                // Start a fresh valid load (epoch 2) before the stale epoch-1 runnable runs.
                val secondLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(loadCommand("https://example.com/second"))
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertFalse(secondLoad.isCompleted)

                completeDocument(listener, webView, replyProxy, "doc-2", "https://example.com")
                assertEquals("""{"status":0}""", secondLoad.await())

                val eval = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(evaluateCommand("req-fresh"))
                }
                val resultWire = """{"kind":"result","documentId":"doc-2","requestId":"req-fresh","ok":true}"""
                listener.onPostMessage(
                    webView,
                    WebMessageCompat(resultWire),
                    Uri.parse("https://example.com"),
                    true,
                    replyProxy,
                )
                assertEquals(resultWire, eval.await())
            } finally {
                page.close()
            }
        }

    @Test
    fun `interactive cross-origin click in shouldOverrideUrlLoading cancels without poisoning current document`() =
        runBlocking(Dispatchers.Unconfined) {
            val context = RuntimeEnvironment.getApplication()
            val page = PluginWebViewPage(
                context,
                "boot();",
                "TestUA",
                allowedOrigin = "https://example.com",
            ) { _, _ -> }
            try {
                val webView = requireNotNull(ShadowWebViewCompat.lastWebView)
                val listener = requireNotNull(ShadowWebViewCompat.lastMessageListener)
                val client = Shadows.shadowOf(webView).webViewClient
                val replyProxy = DummyReplyProxy()

                val initialLoad = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(loadCommand("https://example.com/challenge"))
                }
                completeDocument(listener, webView, replyProxy, "doc-1", "https://example.com")
                assertEquals("""{"status":0}""", initialLoad.await())

                // No programmatic load() in flight: clicking a cross-origin link during show() is blocked
                // without poisoning blockedEpoch on the still-valid allowed-origin page.
                assertTrue(
                    client.shouldOverrideUrlLoading(
                        webView,
                        fakeRequest("https://evil.com/outlink", isMainFrame = true),
                    ),
                )

                val eval = async(start = CoroutineStart.UNDISPATCHED) {
                    page.command(evaluateCommand("req-after-click"))
                }
                val resultWire = """{"kind":"result","documentId":"doc-1","requestId":"req-after-click","ok":true}"""
                listener.onPostMessage(
                    webView,
                    WebMessageCompat(resultWire),
                    Uri.parse("https://example.com"),
                    true,
                    replyProxy,
                )
                assertEquals(resultWire, eval.await())
            } finally {
                page.close()
            }
        }

    @Test
    fun `load rejects non-http schemes even when allowedOrigin is null`() = runBlocking(Dispatchers.Unconfined) {
        val context = RuntimeEnvironment.getApplication()
        val page = PluginWebViewPage(
            context,
            "boot();",
            "TestUA",
            allowedOrigin = null,
        ) { _, _ -> }
        try {
            for (disallowed in listOf(
                "file:///etc/passwd",
                "javascript:alert(1)",
                "intent://launch",
                "content://settings/system",
                "https://user:pass@example.com/secret",
            )) {
                val error = assertThrows(IllegalStateException::class.java) {
                    runBlocking { page.command(loadCommand(disallowed)) }
                }
                assertTrue(
                    error.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"),
                    "Expected WEBVIEW_NAVIGATION_BLOCKED for $disallowed, got ${error.message}",
                )
            }
        } finally {
            page.close()
        }
    }

    private fun completeDocument(
        listener: WebViewCompat.WebMessageListener,
        webView: WebView,
        replyProxy: JavaScriptReplyProxy,
        documentId: String,
        origin: String,
    ) {
        listener.onPostMessage(
            webView,
            WebMessageCompat("""{"kind":"boot","documentId":"$documentId"}"""),
            Uri.parse(origin),
            true,
            replyProxy,
        )
        listener.onPostMessage(
            webView,
            WebMessageCompat("""{"kind":"domcontentloaded","documentId":"$documentId"}"""),
            Uri.parse(origin),
            true,
            replyProxy,
        )
    }

    private fun evaluateCommand(requestId: String): JSONObject = JSONObject()
        .put("kind", "evaluate")
        .put("requestId", requestId)
        .put("script", "return 1;")

    private fun loadCommand(url: String): JSONObject = JSONObject()
        .put("kind", "load")
        .put("url", url)
        .put("headers", JSONObject())
        .put("waitUntil", "domcontentloaded")

    private fun fakeRequest(url: String, isMainFrame: Boolean): WebResourceRequest = object : WebResourceRequest {
        private val parsed = Uri.parse(url)
        override fun getUrl(): Uri = parsed
        override fun isForMainFrame(): Boolean = isMainFrame
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = false
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    private fun <T> runOnBackgroundThread(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        val latch = CountDownLatch(1)
        val worker = Thread {
            result.set(runCatching(block))
            latch.countDown()
        }
        worker.start()
        assertTrue(latch.await(5, TimeUnit.SECONDS), "Background invocation timed out")
        return result.get().getOrThrow()
    }

    @SuppressLint("RestrictedApi")
    private class DummyReplyProxy : JavaScriptReplyProxy() {
        override fun postMessage(message: String) = Unit
        override fun postMessage(arrayBuffer: ByteArray) = Unit
        override fun executeJavaScript(
            javaScript: String,
            receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?,
        ) = Unit
    }

    @Implements(WebViewFeature::class)
    class ShadowWebViewFeature {
        companion object {
            var supported = true

            @JvmStatic
            @Implementation
            fun isFeatureSupported(feature: String): Boolean = supported
        }
    }

    @Implements(WebViewCompat::class)
    class ShadowWebViewCompat {
        companion object {
            var lastWebView: WebView? = null
            var lastMessageOrigins: Set<String>? = null
            var lastMessageListener: WebViewCompat.WebMessageListener? = null
            val documentStartRegistrations = mutableListOf<Pair<String, Set<String>>>()

            fun reset() {
                lastWebView = null
                lastMessageOrigins = null
                lastMessageListener = null
                documentStartRegistrations.clear()
            }

            @JvmStatic
            @Implementation
            fun addWebMessageListener(
                webView: WebView,
                jsObjectName: String,
                allowedOriginRules: Set<String>,
                listener: WebViewCompat.WebMessageListener,
            ) {
                lastWebView = webView
                lastMessageOrigins = allowedOriginRules.toSet()
                lastMessageListener = listener
            }

            @JvmStatic
            @Implementation
            fun removeWebMessageListener(webView: WebView, jsObjectName: String) = Unit

            @JvmStatic
            @Implementation
            fun addDocumentStartJavaScript(
                webView: WebView,
                script: String,
                allowedOriginRules: Set<String>,
            ): ScriptHandler {
                lastWebView = webView
                documentStartRegistrations += script to allowedOriginRules.toSet()
                return ScriptHandler { }
            }
        }
    }
}
