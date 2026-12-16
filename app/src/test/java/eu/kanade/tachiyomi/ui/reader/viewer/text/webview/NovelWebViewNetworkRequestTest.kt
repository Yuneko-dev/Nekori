package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.jsplugin.source.JsImageRequestInit
import okhttp3.Request
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Captures the real request built by the viewer; only the source snapshot and HTTP execution are mocked. */
class NovelWebViewNetworkRequestTest {

    @ParameterizedTest
    @ValueSource(strings = ["image/png", "IMAGE/PNG", "text/plain, Image/WebP;q=0.8"])
    fun `extensionless image Accept values apply plugin headers over browser headers`(accept: String) {
        val request = intercept(
            headers = mapOf("aCcEpT" to accept, "X-Token" to "browser-token", "Origin" to "https://source.example"),
            init = JsImageRequestInit(headers = mapOf("X-Token" to "plugin-token")),
        )

        assertNotNull(request)
        assertEquals("https://source.example/cover?id=1", request!!.url.toString())
        assertEquals("GET", request.method)
        assertEquals("plugin-token", request.header("X-Token"))
        assertEquals(accept, request.header("Accept"))
        assertEquals("https://source.example", request.header("Origin"))
        assertNull(request.body)
    }

    @Test
    fun `header only image init defaults incoming HEAD to GET`() {
        val request = intercept(
            method = "HEAD",
            init = JsImageRequestInit(headers = mapOf("X-Token" to "plugin-token")),
        )

        assertEquals("GET", request!!.method)
        assertEquals("plugin-token", request.header("X-Token"))
        assertNull(request.body)
    }

    @ParameterizedTest
    @ValueSource(strings = ["GET", "HEAD"])
    fun `explicit image init POST and body take precedence over browser method`(method: String) {
        val request = intercept(
            method = method,
            headers = mapOf("Accept" to "IMAGE/PNG", "Referer" to "https://source.example/chapter"),
            init = JsImageRequestInit(
                method = "POST",
                headers = mapOf("X-Token" to "plugin-token", "Content-Type" to "application/json"),
                body = "{\"image\":\"cover\"}",
            ),
        )

        assertEquals("POST", request!!.method)
        assertEquals("plugin-token", request.header("X-Token"))
        assertEquals("application/json", request.header("Content-Type"))
        assertEquals("https://source.example/chapter", request.header("Referer"))
        val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals("{\"image\":\"cover\"}", body)
    }

    @Test
    fun `explicit image init HEAD stays HEAD without a body`() {
        val request = intercept(
            method = "HEAD",
            init = JsImageRequestInit(method = "HEAD", headers = mapOf("X-Token" to "plugin-token"), body = "ignored"),
        )

        assertEquals("HEAD", request!!.method)
        assertEquals("plugin-token", request.header("X-Token"))
        assertNull(request.body)
    }

    @Test
    fun `HEAD without JS image init remains HEAD`() {
        val request = intercept(method = "HEAD")

        assertEquals("HEAD", request!!.method)
        assertEquals("IMAGE/PNG", request.header("Accept"))
        assertNull(request.header("X-Token"))
        assertNull(request.body)
    }

    @Test
    fun `non image Accept does not apply JS image init`() {
        val request = intercept(
            method = "HEAD",
            headers = mapOf("Accept" to "text/html", "X-Token" to "browser-token"),
            init = JsImageRequestInit(method = "POST", headers = mapOf("X-Token" to "plugin-token"), body = "image"),
        )

        assertEquals("HEAD", request!!.method)
        assertEquals("browser-token", request.header("X-Token"))
        assertNull(request.body)
    }

    @Test
    fun `image extension fallback still applies init without an image Accept`() {
        val request = intercept(
            url = "https://source.example/cover.WeBp?id=1",
            headers = mapOf("Accept" to "*/*"),
            init = JsImageRequestInit(headers = mapOf("X-Token" to "plugin-token")),
        )

        assertEquals("GET", request!!.method)
        assertEquals("plugin-token", request.header("X-Token"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["Range", "rAnGe"])
    fun `byte range requests are not proxied even when image init is available`(rangeName: String) {
        assertNull(
            intercept(
                headers = mapOf("Accept" to "IMAGE/PNG", rangeName to "bytes=0-99"),
                init = JsImageRequestInit(method = "POST", body = "image"),
            ),
        )
    }

    @Test
    fun `non web resources and unsupported methods without init do not create network calls`() {
        assertNull(intercept(url = "tsundoku-novel-image://cover.png"))
        assertNull(intercept(method = "POST"))
    }

    @Test
    fun `plugin resources without a document request scope are denied before HTTP`() {
        val result = interceptReaderRequest(
            "https://source.example/cover.png",
            "GET",
            emptyMap(),
            JsImageRequestInit(),
            withRequestScope = false,
        )
        assertNull(result.request)
        assertNotNull(result.response)
        assertNull(result.usedPluginClient)
        assertEquals("HTTP 403", result.imageErrors["https://source.example/cover.png"])
    }

    @Test
    fun `image errors are recorded on HTTP failures and network exceptions and cleared on success`() {
        val url = "https://source.example/cover.png"
        val httpError = interceptReaderRequest(
            url = url,
            method = "GET",
            headers = mapOf("Accept" to "image/png"),
            init = null,
            responseCode = 404,
        )
        assertEquals("HTTP 404", httpError.imageErrors[url])

        val timeoutError = interceptReaderRequest(
            url = url,
            method = "GET",
            headers = mapOf("Accept" to "image/png"),
            init = null,
            networkError = java.net.SocketTimeoutException("timeout"),
        )
        assertEquals("Timed out", timeoutError.imageErrors[url])

        val recovered = interceptReaderRequest(
            url = url,
            method = "GET",
            headers = mapOf("Accept" to "image/png"),
            init = null,
            responseCode = 200,
            initialImageErrors = mapOf(url to "HTTP 404"),
        )
        assertNull(recovered.imageErrors[url])

        val nonImage = interceptReaderRequest(
            url = "https://source.example/script.js",
            method = "GET",
            headers = mapOf("Accept" to "text/javascript"),
            init = null,
            responseCode = 500,
        )
        assertNull(nonImage.imageErrors["https://source.example/script.js"])

        val saturated = (1..256).associate { "https://source.example/old-$it.png" to "HTTP 404" }
        val bounded = interceptReaderRequest(
            url = "https://source.example/new.png",
            method = "GET",
            headers = mapOf("Accept" to "image/png"),
            init = null,
            responseCode = 404,
            initialImageErrors = saturated,
        )
        assertEquals(mapOf("https://source.example/new.png" to "HTTP 404"), bounded.imageErrors)
    }

    @Test
    fun `closed document request scopes deny resources before HTTP`() {
        val result = interceptReaderRequest(
            "https://source.example/cover.png",
            "GET",
            emptyMap(),
            JsImageRequestInit(),
            closeScope = true,
        )
        assertNull(result.request)
        assertNotNull(result.response)
        assertNull(result.usedPluginClient)
        assertEquals("HTTP 403", result.imageErrors["https://source.example/cover.png"])
    }

    private fun intercept(
        url: String = "https://source.example/cover?id=1",
        method: String = "GET",
        headers: Map<String, String> = mapOf("Accept" to "IMAGE/PNG"),
        init: JsImageRequestInit? = null,
    ): Request? {
        val result = interceptReaderRequest(url, method, headers, init)
        if (result.request == null) {
            assertNull(result.response)
        } else {
            assertNotNull(result.response)
            assertEquals(init != null, result.usedPluginClient)
        }
        return result.request
    }
}
