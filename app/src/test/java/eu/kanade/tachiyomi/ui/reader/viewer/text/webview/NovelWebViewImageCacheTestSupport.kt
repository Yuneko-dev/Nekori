package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import android.webkit.WebResourceResponse
import kotlinx.coroutines.CoroutineScope
import java.io.File
import java.io.InputStream

internal fun testNovelWebViewImageCache(directory: File, scope: CoroutineScope) =
    NovelWebViewImageCache(directory, scope) { mimeType, encoding, data ->
        CloseableWebResourceResponse(mimeType, encoding, data)
    }

private class CloseableWebResourceResponse(
    private val responseMimeType: String,
    encoding: String,
    private val body: InputStream,
) : WebResourceResponse(responseMimeType, encoding, body) {
    override fun getMimeType(): String = responseMimeType
    override fun getData(): InputStream = body
}
