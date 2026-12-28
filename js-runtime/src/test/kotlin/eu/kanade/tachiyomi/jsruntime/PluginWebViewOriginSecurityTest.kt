package eu.kanade.tachiyomi.jsruntime

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowWebViewFeature::class, ShadowWebViewCompat::class])
class PluginWebViewOriginSecurityTest {
    private val backend = PluginWebViewBackend(RuntimeEnvironment.getApplication(), { "TestUA" }, { 4 }) { _, _, _ -> }
    private val view get() = checkNotNull(ShadowWebViewCompat.view)
    private val client get() = Shadows.shadowOf(view).webViewClient

    @After
    fun tearDown() {
        backend.close("page")
        ShadowWebViewCompat.view = null
        ShadowWebViewCompat.listener = null
        ShadowWebViewCompat.rules.clear()
    }

    @Test
    fun `V3 loadHtml permits its internal data URL and cross-origin navigation`() = withPage {
        assertEquals(List(3) { setOf("*") }, ShadowWebViewCompat.rules)
        val html = JSONObject().put("kind", "loadHtml").put("baseURL", "https://base.test/")
            .put("html", "<p>hello</p>").put("waitUntil", "load")
        val pending = async(start = CoroutineStart.UNDISPATCHED) { backend.command("page", html) }
        val data = "data:text/html,%3Cp%3Ehello%3C/p%3E"
        assertNull(client.shouldInterceptRequest(view, request(data)))
        client.onPageStarted(view, data, null)
        assertNull(PluginWebViewSessions.sessions.value.single().url)
        assertEquals("Source", PluginWebViewSessions.sessions.value.single().pluginName)
        assertFalse(client.shouldOverrideUrlLoading(view, request("https://other.test/")))
        completeDocument("https://base.test")
        assertEquals("""{"status":0}""", pending.await())
    }

    @Test
    fun `hidden fetch scopes scripts and messages and permits same-origin redirects`() = withPage(ORIGIN) {
        assertEquals(List(3) { setOf(ORIGIN) }, ShadowWebViewCompat.rules)
        val pending = startLoad()
        val redirect = request("https://Example.COM:443/next")
        assertFalse(client.shouldOverrideUrlLoading(view, redirect))
        assertNull(client.shouldInterceptRequest(view, redirect))
        assertNull(client.shouldInterceptRequest(view, request("https://cdn.test/app.js", main = false)))
        assertFalse(client.shouldOverrideUrlLoading(view, request("about:blank")))
        client.onPageStarted(view, redirect.url.toString(), null)
        completeDocument("https://example.com:8443")
        yield()
        assertFalse(pending.isCompleted)
        completeDocument("https://example.com:443")
        assertEquals("""{"status":0}""", pending.await().getOrThrow())
    }

    @Test
    fun `cross-origin redirect rejects the hidden load`() = withPage(ORIGIN) {
        val pending = startLoad()
        assertTrue(client.shouldOverrideUrlLoading(view, request("https://other.test/redirect")))
        assertBlocked(pending.await())
    }

    @Test
    fun `cross-origin POST is intercepted on the IO thread and rejects the hidden load`() = withPage(ORIGIN) {
        val pending = startLoad()
        val webView = view
        val webClient = client
        val response = withContext(Dispatchers.IO) {
            webClient.shouldInterceptRequest(webView, request("http://example.com/post", method = "POST"))
        }
        assertEquals(403, response?.statusCode)
        assertBlocked(pending.await())
    }

    @Test
    fun `an off-origin page start rejects a redirect missed by interception`() = withPage(ORIGIN) {
        val pending = startLoad()
        client.onPageStarted(view, "https://example.com:8443/", null)
        assertBlocked(pending.await())
    }

    private fun withPage(origin: String? = null, test: suspend CoroutineScope.() -> Unit) = runBlocking {
        backend.open(
            "page",
            JSONObject().put("bootstrap", "boot()").put("navigationOrigin", origin)
                .put("pluginId", "source").put("pluginName", "Source").put("interactive", origin == null),
        )
        backend.command("page", JSONObject().put("kind", "addInitScript").put("script", "init()"))
        withTimeout(5_000, test)
    }

    private fun CoroutineScope.startLoad() = async(start = CoroutineStart.UNDISPATCHED) {
        val command = JSONObject().put("kind", "load").put("url", "$ORIGIN/start")
            .put("headers", JSONObject()).put("waitUntil", "load")
        runCatching { backend.command("page", command) }
    }

    private fun assertBlocked(result: Result<String?>) {
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("WEBVIEW_NAVIGATION_BLOCKED"))
    }

    private fun completeDocument(origin: String) {
        for (kind in listOf("boot", "load")) {
            val message = WebMessageCompat("""{"kind":"$kind","documentId":"$origin"}""")
            checkNotNull(ShadowWebViewCompat.listener).onPostMessage(view, message, Uri.parse(origin), true, Reply())
        }
    }

    private fun request(url: String, main: Boolean = true, method: String = "GET") = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = method
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }

    @SuppressLint("RestrictedApi")
    private class Reply : JavaScriptReplyProxy() {
        override fun postMessage(message: String) = Unit
        override fun postMessage(arrayBuffer: ByteArray) = Unit
        override fun executeJavaScript(
            javaScript: String,
            receiver: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?,
        ) = Unit
    }

    companion object {
        private const val ORIGIN = "https://example.com"
    }
}

@Implements(WebViewFeature::class)
class ShadowWebViewFeature {
    companion object {
        @JvmStatic
        @Implementation
        fun isFeatureSupported(feature: String) = true
    }
}

@Implements(WebViewCompat::class)
class ShadowWebViewCompat {
    companion object {
        var view: WebView? = null
        var listener: WebViewCompat.WebMessageListener? = null
        val rules = mutableListOf<Set<String>>()

        @JvmStatic
        @Implementation
        fun addWebMessageListener(
            webView: WebView,
            jsObjectName: String,
            origins: Set<String>,
            callback: WebViewCompat.WebMessageListener,
        ) {
            view = webView
            listener = callback
            rules += origins
        }

        @JvmStatic
        @Implementation
        fun removeWebMessageListener(webView: WebView, jsObjectName: String) = Unit

        @JvmStatic
        @Implementation
        fun addDocumentStartJavaScript(webView: WebView, script: String, origins: Set<String>): ScriptHandler {
            rules += origins
            return ScriptHandler { }
        }
    }
}
