package eu.kanade.presentation.webview

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.days

class BrowserAdBlockTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `fresh filter cache skips network and expired cache refreshes`() {
        val old = "[Adblock Plus 2.0]\n||old.example^\n"
        val updated = "[Adblock Plus 2.0]\n||new.example^\n"
        val file = File(directory, "filters.txt").apply { writeText(old) }
        withFilterServer(200, updated) { url, requests ->
            val list = BrowserFilterList(file, url, 1.days)
            val client = OkHttpClient()

            assertFalse(runBlocking { list.update(client) })
            assertEquals(0, requests.get())
            assertEquals(old, file.readText())

            assertTrue(file.setLastModified(System.currentTimeMillis() - 2.days.inWholeMilliseconds))
            assertTrue(runBlocking { list.update(client) })
            assertEquals(1, requests.get())
            assertEquals(updated, file.readText())
            assertFalse(list.expired)
            assertFalse(File(directory, "filters.txt.tmp").exists())
        }
    }

    @Test
    fun `HTTP failure preserves expired filter cache`() {
        assertRejectedDownload(503, "Service unavailable")
    }

    @Test
    fun `invalid filter download preserves expired filter cache`() {
        assertRejectedDownload(200, "<html>Not a filter list</html>")
    }

    private fun assertRejectedDownload(status: Int, body: String) {
        val old = "[Adblock Plus 2.0]\n||old.example^\n"
        val file = File(directory, "filters.txt").apply { writeText(old) }
        assertTrue(file.setLastModified(System.currentTimeMillis() - 2.days.inWholeMilliseconds))
        val modified = file.lastModified()
        withFilterServer(status, body) { url, requests ->
            val list = BrowserFilterList(file, url, 1.days)
            assertThrows(IOException::class.java) { runBlocking { list.update(OkHttpClient()) } }
            assertEquals(1, requests.get())
            assertEquals(old, file.readText())
            assertEquals(modified, file.lastModified())
            assertFalse(File(directory, "filters.txt.tmp").exists())
        }
    }

    private fun withFilterServer(status: Int, body: String, block: (String, AtomicInteger) -> Unit) {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/filters.txt") { exchange ->
            requests.incrementAndGet()
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/filters.txt", requests)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `only HTTP subresources with a known HTTP window document are eligible`() {
        assertTrue(BrowserAdBlock.eligible(false, "https://cdn.example/ad.js", "https://novels.example/1"))
        assertFalse(BrowserAdBlock.eligible(true, "https://ads.example/", "https://novels.example/"))
        assertFalse(BrowserAdBlock.eligible(false, "data:image/png,abc", "https://novels.example/"))
        assertFalse(BrowserAdBlock.eligible(false, "https://cdn.example/ad.js", null))
        assertFalse(BrowserAdBlock.eligible(false, "https://cdn.example/ad.js", "about:blank"))
        assertFalse(BrowserAdBlock.eligible(false, "https:///missing-host", "https://novels.example/"))
    }

    @Test
    fun `request destination overrides suffix and headers are case insensitive`() {
        assertEquals(
            "image",
            BrowserAdBlock.resourceType("https://cdn.example/pixel.js", mapOf("sec-fetch-dest" to "image")),
        )
        assertEquals(
            "subdocument",
            BrowserAdBlock.resourceType("https://frame.example/", mapOf("Sec-Fetch-Dest" to "iframe")),
        )
        assertEquals(
            "xmlhttprequest",
            BrowserAdBlock.resourceType("https://novels.example/api", mapOf("x-requested-with" to "XMLHttpRequest")),
        )
    }

    @Test
    fun `unknown fetch stays other while suffix fallback ignores query and fragment`() {
        assertEquals(
            "other",
            BrowserAdBlock.resourceType("https://novels.example/api", mapOf("Sec-Fetch-Dest" to "empty")),
        )
        assertEquals("image", BrowserAdBlock.resourceType("https://cdn.example/chapter.AVIF?sig=js#js", emptyMap()))
        assertEquals("script", BrowserAdBlock.resourceType("https://cdn.example/ads.js?v=1", emptyMap()))
        assertEquals("other", BrowserAdBlock.resourceType("https://novels.example/", mapOf("Accept" to "text/html")))
    }
}
