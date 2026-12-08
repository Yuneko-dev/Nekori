package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import eu.kanade.tachiyomi.jsplugin.source.JsImageRequestInit
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI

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

    private fun intercept(
        url: String = "https://source.example/cover?id=1",
        method: String = "GET",
        headers: Map<String, String> = mapOf("Accept" to "IMAGE/PNG"),
        init: JsImageRequestInit? = null,
    ): Request? {
        val parsed = URI(url)
        val uri = mockk<Uri>()
        every { uri.toString() } returns url
        every { uri.scheme } returns parsed.scheme
        every { uri.path } returns parsed.path
        val resourceRequest = mockk<WebResourceRequest> {
            every { getUrl() } returns uri
            every { getMethod() } returns method
            every { requestHeaders } returns headers
        }
        val activity = mockk<ReaderActivity>()
        val viewModel = mockk<ReaderViewModel>()
        every { activity.viewModel } returns viewModel
        if (init != null) {
            val source = mockk<JsSource> { every { currentImageRequestInit() } returns init }
            every { viewModel.getSource() } returns source
        } else {
            every { viewModel.getSource() } returns null
        }

        val captured = slot<Request>()
        val call = mockk<Call>()
        val httpClient = mockk<OkHttpClient> { every { newCall(capture(captured)) } returns call }
        val network = mockk<NetworkHelper> { every { client } returns httpClient }
        val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
        every { viewer.activity } returns activity
        every { viewer getProperty "networkHelper" } returns network
        every { viewer["interceptNetworkRequest"](any<WebResourceRequest>()) } answers { callOriginal() }
        NovelWebViewViewer::class.java.getDeclaredField("activity").apply { isAccessible = true }.set(viewer, activity)

        "image".toResponseBody("image/png".toMediaType()).use { body ->
            every { call.execute() } answers {
                Response.Builder().request(captured.captured).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK").body(body).build()
            }
            val interceptor = NovelWebViewViewer::class.java
                .getDeclaredMethod("interceptNetworkRequest", WebResourceRequest::class.java)
                .apply { isAccessible = true }
            val result = interceptor.invoke(viewer, resourceRequest)
            if (!captured.isCaptured) assertNull(result)
        }
        return if (captured.isCaptured) captured.captured else null
    }
}
