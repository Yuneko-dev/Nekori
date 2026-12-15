package eu.kanade.tachiyomi.network

import com.sun.net.httpserver.HttpServer
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress

class RemoteImageSecurityTest {

    private lateinit var server: HttpServer

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            start()
        }
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    // Stand-in for the Public Suffix List, which JVM unit tests can't load from the Android build of OkHttp.
    private val psl: (String) -> String? = { host ->
        val labels = host.split('.')
        val suffix = if (labels.takeLast(2).joinToString(".") in setOf("github.io", "com.cn")) 2 else 1
        labels.takeIf { it.size > suffix }?.takeLast(suffix + 1)?.joinToString(".")
    }

    @Test
    fun `forwardedHeaders drops transfer, content-type, and cookie headers`() {
        val headers = Headers.Builder()
            .add("Content-Encoding", "gzip")
            .add("Content-Length", "1234")
            .add("Transfer-Encoding", "chunked")
            .add("Connection", "keep-alive")
            .add("Keep-Alive", "timeout=5")
            .add("Set-Cookie", "sid=secret; HttpOnly")
            .add("Content-Type", "image/png")
            .add("Cache-Control", "public, max-age=3600")
            .add("ETag", "\"abc\"")
            .add("X-Custom", "a")
            .add("X-Custom", "b")
            .build()

        val forwarded = forwardedHeaders(headers)

        assertEquals(
            mapOf(
                "Cache-Control" to "public, max-age=3600",
                "ETag" to "\"abc\"",
                "X-Custom" to "a, b",
            ),
            forwarded,
        )
    }

    @Test
    fun `isSourceHost matches the source site and its subdomains only`() {
        val source = "www.novelsite.com"
        listOf("novelsite.com", "www.novelsite.com", "cdn.novelsite.com", "IMG.NovelSite.com").forEach {
            assertTrue(isSourceHost(it, source, psl), it)
        }
        listOf("i.imgur.com", "novelsite.com.evil.net", "othersite.com").forEach {
            assertFalse(isSourceHost(it, source, psl), it)
        }
        assertFalse(isSourceHost("other.github.io", "novels.github.io", psl))
        assertFalse(isSourceHost("attacker.github.io", "www.github.io", psl))
        assertFalse(isSourceHost("novelsite.com", null, psl))
    }

    @Test
    fun `isSourceHost keeps hosts under a multi-part suffix apart`() {
        assertFalse(isSourceHost("pictures.com.cn", "novels.com.cn", psl))
        assertTrue(isSourceHost("img.novels.com.cn", "novels.com.cn", psl))
    }

    @Test
    fun `isSourceHost uses the registrable domain for sibling subdomains`() {
        val site: (String) -> String? = { "novelsite.com".takeIf { _ -> it.endsWith(".novelsite.com") } }
        assertTrue(isSourceHost("cdn.novelsite.com", "read.novelsite.com", site))
        // Without a suffix list only the source host and its own subdomains match.
        assertFalse(isSourceHost("cdn.novelsite.com", "read.novelsite.com") { null })
    }

    @Test
    fun `source headers stop at a redirect to another site`() {
        val seenApiKey = mutableMapOf<String, String?>()
        val seenCookie = mutableMapOf<String, String?>()
        val seenReferer = mutableMapOf<String, String?>()
        val port = server.address.port
        server.createContext("/hop") { exchange ->
            seenApiKey[exchange.requestURI.path] = exchange.requestHeaders.getFirst("X-API-Key")
            seenCookie[exchange.requestURI.path] = exchange.requestHeaders.getFirst("Cookie")
            seenReferer[exchange.requestURI.path] = exchange.requestHeaders.getFirst("Referer")
            val next = when (exchange.requestURI.path) {
                "/hop/1" -> "http://127.0.0.1:$port/hop/2"
                "/hop/2" -> "http://localhost:$port/hop/3"
                else -> null
            }
            next?.let { exchange.responseHeaders.add("Location", it) }
            exchange.sendResponseHeaders(if (next != null) 302 else 200, -1)
            exchange.close()
        }
        val client = OkHttpClient.Builder()
            .addNetworkInterceptor(CrossSiteRedirectInterceptor)
            .build()
        val request = Request.Builder()
            .url("http://127.0.0.1:$port/hop/1")
            .header("X-API-Key", "k")
            .header("Cookie", "session=1")
            .header("Referer", "https://example.org/")
            .build()
        client.newCall(request).execute().close()
        assertEquals(mapOf("/hop/1" to "k", "/hop/2" to "k", "/hop/3" to null), seenApiKey)
        assertEquals(mapOf("/hop/1" to "session=1", "/hop/2" to "session=1", "/hop/3" to null), seenCookie)
        assertEquals(
            mapOf(
                "/hop/1" to "https://example.org/",
                "/hop/2" to "https://example.org/",
                "/hop/3" to "https://example.org/",
            ),
            seenReferer,
        )
    }
}
