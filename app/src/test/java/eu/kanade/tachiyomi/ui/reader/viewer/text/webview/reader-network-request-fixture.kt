@file:Suppress("ktlint:standard:filename")

package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import eu.kanade.tachiyomi.jsplugin.source.JsImageRequestInit
import eu.kanade.tachiyomi.jsplugin.source.JsSource
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.util.chapter.PluginChapterRequestPolicy
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal data class InterceptedReaderRequest(
    val request: Request?,
    val response: WebResourceResponse?,
    val usedPluginClient: Boolean?,
    val imageErrors: Map<String, String> = emptyMap(),
)

/** Real request construction and document policy; only the source snapshot and HTTP transport are fixtures. */
internal fun interceptReaderRequest(
    url: String,
    method: String,
    headers: Map<String, String>,
    init: JsImageRequestInit?,
    withRequestScope: Boolean = true,
    closeScope: Boolean = false,
    responseCode: Int = 200,
    networkError: Throwable? = null,
    initialImageErrors: Map<String, String> = emptyMap(),
): InterceptedReaderRequest {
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
    val source = if (init != null) mockk<JsSource>() else null
    val context = source?.let {
        mockk<JsSource.DocumentContext> {
            every { this@mockk.source } returns source
            every { imageRequestInit } returns init!!
        }.also { snapshot -> every { source.isCurrent(snapshot) } returns true }
    }
    val activity = mockk<ReaderActivity>()
    val viewModel = mockk<ReaderViewModel>()
    every { activity.viewModel } returns viewModel
    every { viewModel.getSource() } returns source

    var captured: Request? = null
    var usedPluginClient: Boolean? = null
    val body = "image".toResponseBody("image/png".toMediaType())
    fun client(plugin: Boolean) = OkHttpClient.Builder().addInterceptor { chain ->
        captured = chain.request()
        usedPluginClient = plugin
        networkError?.let { throw it }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(responseCode).message(if (responseCode == 200) "OK" else "Error").body(body).build()
    }.build()
    val network = mockk<NetworkHelper>(relaxed = true) {
        every { client } returns client(false)
        every { jsPluginClient } returns client(true)
        every { pluginMediaClient } returns client(true)
        every { domainForwarding.rewrite(any(), fromJsPlugin = true) } answers { firstArg() }
    }
    val scope = if (context != null && withRequestScope) {
        PluginChapterRequestPolicy(context, network).newRequestScope()
    } else {
        null
    }
    if (closeScope) scope?.close()
    val viewer = spyk(mockk<NovelWebViewViewer>(relaxed = true), recordPrivateCalls = true)
    every { viewer.activity } returns activity
    every { viewer getProperty "networkHelper" } returns network
    every { viewer["interceptNetworkRequest"](any<WebResourceRequest>()) } answers { callOriginal() }
    fun setField(name: String, value: Any?) = NovelWebViewViewer::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(viewer, value)
    val imageErrors = ConcurrentHashMap(initialImageErrors)
    setField("activity", activity)
    setField("currentSourceContext", context)
    setField("documentRequestScope", scope)
    setField("imageErrors", imageErrors)
    return try {
        val response = NovelWebViewViewer::class.java
            .getDeclaredMethod("interceptNetworkRequest", WebResourceRequest::class.java)
            .apply { isAccessible = true }
            .invoke(viewer, resourceRequest) as WebResourceResponse?
        InterceptedReaderRequest(captured, response, usedPluginClient, imageErrors.toMap())
    } finally {
        // Android's local unit-test response stub does not retain the InputStream constructor argument.
        body.close()
        scope?.close()
    }
}
