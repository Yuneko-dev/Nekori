package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.webkit.WebResourceResponse
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.io.InputStream

internal fun testNovelWebViewImageCache(directory: File, scope: CoroutineScope) =
    NovelWebViewImageCache(directory, scope) { mimeType, encoding, statusCode, reasonPhrase, headers, data ->
        CloseableWebResourceResponse(mimeType, encoding, statusCode, reasonPhrase, headers, data)
    }

private class CloseableWebResourceResponse(
    private val responseMimeType: String,
    private val responseEncoding: String?,
    private val responseStatusCode: Int,
    private val responseReasonPhrase: String,
    private val headers: Map<String, String>,
    private val body: InputStream,
) : WebResourceResponse(
    responseMimeType,
    responseEncoding,
    responseStatusCode,
    responseReasonPhrase,
    headers,
    body,
) {
    override fun getMimeType(): String = responseMimeType
    override fun getEncoding(): String? = responseEncoding
    override fun getStatusCode(): Int = responseStatusCode
    override fun getReasonPhrase(): String = responseReasonPhrase
    override fun getResponseHeaders(): Map<String, String> = headers
    override fun getData(): InputStream = body
}
