package eu.kanade.tachiyomi.ui.reader.viewer.text.webview

import eu.kanade.tachiyomi.source.model.ChapterContentPolicy
import okhttp3.HttpUrl
import java.net.URI

/** Prepared document data, not a request capability or a stored permission grant. */
internal class NovelReaderDocumentPolicy private constructor(
    val baseUrl: String,
    val origin: String,
    val injectDocumentStartJavaScript: String?,
) {
    /** Compare prepared origins, including a return from an override to the source's default. */
    fun requiresDocumentNavigation(next: NovelReaderDocumentPolicy): Boolean = next.origin != origin

    companion object {
        /**
         * [resolvedBaseUrl] is already resolved/forwarded by the owning source context. Never pass an opaque
         * work/chapter identity here. Default/same-origin documents keep that full resource directory.
         * Authorization is injected from the active source snapshot, not inferred from chapter data.
         */
        fun prepare(
            resolvedBaseUrl: String,
            chapter: ChapterContentPolicy,
            isExplicitOriginAllowed: (String) -> Boolean,
            localVideo: Boolean = false,
        ): NovelReaderDocumentPolicy {
            val resolvedOrigin = requireNotNull(httpOrigin(resolvedBaseUrl)) { "Invalid reader document base URL" }
            val explicitOrigin = checkedExplicitOrigin(chapter.origin, isExplicitOriginAllowed)
            val origin = explicitOrigin ?: resolvedOrigin
            return NovelReaderDocumentPolicy(
                baseUrl = if (origin == resolvedOrigin) resolvedBaseUrl else "$origin/",
                origin = origin,
                injectDocumentStartJavaScript = chapter.injectDocumentStartJavaScript.takeUnless { localVideo },
            )
        }
    }
}

private fun checkedExplicitOrigin(origin: String?, isAllowed: (String) -> Boolean): String? {
    if (origin == null) return null
    require(httpOrigin(origin) == origin) { "Expected a canonical HTTP(S) chapter origin" }
    require(isAllowed(origin)) { "Chapter origin is not permitted by the active source policy" }
    return origin
}

/** Origin serialization only; host-permission pattern parsing/matching stays in the shared policy owner. */
private fun httpOrigin(url: String): String? = runCatching {
    val uri = URI(url)
    val scheme = uri.scheme?.lowercase() ?: return null
    if ((scheme != "http" && scheme != "https") || uri.rawUserInfo != null) return null
    val host = uri.host ?: return null
    if (uri.port !in -1..65535) return null
    val serializedHost = originHost(scheme, host) ?: return null
    val defaultPort = if (scheme == "https") 443 else 80
    val port = uri.port.takeUnless { it == -1 || it == defaultPort }
    "$scheme://$serializedHost${port?.let { ":$it" }.orEmpty()}"
}.getOrNull()

private fun originHost(scheme: String, host: String): String? {
    val canonicalHost = HttpUrl.Builder().scheme(scheme).host(host).build().host
    if (':' in canonicalHost) return "[$canonicalHost]"
    if (':' in host) {
        // InetAddress/OkHttp may unmap IPv4-mapped IPv6; browser origins retain IPv6 syntax.
        val parts = canonicalHost.split('.').map { it.toInt() }
        if (parts.size != 4) return null
        return "[::ffff:${(parts[0] * 256 + parts[1]).toString(16)}:${(parts[2] * 256 + parts[3]).toString(16)}]"
    }
    val lastLabel = canonicalHost.removeSuffix(".").substringAfterLast('.')
    val endsInNumber = lastLabel.all { it in '0'..'9' } ||
        (lastLabel.startsWith("0x") && lastLabel.drop(2).all { it in '0'..'9' || it in 'a'..'f' })
    if (endsInNumber) {
        // A canonical browser IPv4 origin cannot use abbreviated, octal, hex or trailing-dot spelling.
        val parts = canonicalHost.split('.')
        if (parts.size != 4 || parts.any {
                val number = it.toIntOrNull()
                number == null || number !in 0..255 || number.toString() != it
            }
        ) {
            return null
        }
    }
    return canonicalHost
}
