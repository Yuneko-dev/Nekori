package eu.kanade.tachiyomi.network

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.interceptor.DomainForwarding
import eu.kanade.tachiyomi.network.interceptor.DomainForwardingInterceptor
import eu.kanade.tachiyomi.network.interceptor.isJsPluginOrigin
import eu.kanade.tachiyomi.network.interceptor.markPluginDomainForwarding
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.net.InetSocketAddress

class DomainForwardingRedirectTest {

    @Test
    fun `domain forwarding preserves custom headers while cross-site 302 redirect still strips them`() {
        val seenApiKey = mutableMapOf<String, String?>()
        val seenCookie = mutableMapOf<String, String?>()
        val seenReferer = mutableMapOf<String, String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext("/hop") { exchange ->
            seenApiKey[exchange.requestURI.path] = exchange.requestHeaders.getFirst("X-API-Key")
            seenCookie[exchange.requestURI.path] = exchange.requestHeaders.getFirst("Cookie")
            seenReferer[exchange.requestURI.path] = exchange.requestHeaders.getFirst("Referer")
            if (exchange.requestURI.path == "/hop/1") {
                exchange.responseHeaders.add("Location", "http://localhost:$port/hop/2")
                exchange.sendResponseHeaders(302, -1)
            } else {
                exchange.sendResponseHeaders(200, -1)
            }
            exchange.close()
        }
        server.start()

        try {
            val domainForwarding = DomainForwarding(
                InMemoryPreferenceStore().getString("domain_forwarding", "[]"),
            ).apply {
                put("http://source.invalid:$port", "http://127.0.0.1:$port", global = true)
            }
            val client = OkHttpClient.Builder()
                .addInterceptor(DomainForwardingInterceptor(domainForwarding))
                .addNetworkInterceptor(CrossSiteRedirectInterceptor)
                .build()
            val request = Request.Builder()
                .url("http://source.invalid:$port/hop/1")
                .header("X-API-Key", "secret")
                .header("Cookie", "sid=1")
                .header("Referer", "https://example.org/")
                .build()

            client.newCall(request).execute().close()

            assertEquals(mapOf("/hop/1" to "secret", "/hop/2" to null), seenApiKey)
            assertEquals(mapOf("/hop/1" to "sid=1", "/hop/2" to null), seenCookie)
            assertEquals(
                mapOf("/hop/1" to "https://example.org/", "/hop/2" to "https://example.org/"),
                seenReferer,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `plugin media forwarding rewrites non-global rules without tagging JsPluginOrigin`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        var hit = false
        server.createContext("/seg.ts") { exchange ->
            hit = true
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()

        try {
            val domainForwarding = DomainForwarding(
                InMemoryPreferenceStore().getString("domain_forwarding", "[]"),
            ).apply {
                put("http://source.invalid:$port", "http://127.0.0.1:$port", global = false)
            }
            var sawJsOrigin = true
            val client = OkHttpClient.Builder()
                .addInterceptor(DomainForwardingInterceptor(domainForwarding))
                .addInterceptor { chain ->
                    sawJsOrigin = chain.request().isJsPluginOrigin
                    chain.proceed(chain.request())
                }
                .build()
                .markPluginDomainForwarding()

            client.newCall(Request.Builder().url("http://source.invalid:$port/seg.ts").build()).execute().close()

            assertEquals(true, hit)
            assertFalse(sawJsOrigin)
        } finally {
            server.stop(0)
        }
    }
}
