package eu.kanade.presentation.webview

import eu.kanade.tachiyomi.network.await
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Duration

internal class BrowserFilterList(
    val file: File,
    private val url: String,
    private val lifetime: Duration,
) {
    val expired get() = System.currentTimeMillis() - file.lastModified() >= lifetime.inWholeMilliseconds

    // Only replace the last good list after a complete, bounded download.
    suspend fun update(client: OkHttpClient): Boolean {
        if (!expired) return false
        val request = Request.Builder().url(url).build()
        val text = client.newCall(request).await().use { response ->
            if (response.code != 200) throw IOException("Filter HTTP ${response.code}")
            val source = response.body.source()
            if (source.request(8L * 1024 * 1024 + 1)) throw IOException("Filter too large")
            source.readUtf8()
        }
        if (!text.startsWith("[Adblock Plus") || !text.lineSequence().any { it.startsWith("||") }) {
            throw IOException("Invalid filter list: ${file.name}")
        }
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.writeText(text)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
        return true
    }
}
