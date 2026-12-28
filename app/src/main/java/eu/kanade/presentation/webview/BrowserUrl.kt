package eu.kanade.presentation.webview

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

/** External browser destinations, never plugin-owned work/chapter identities. */
internal object BrowserUrl {
    fun parse(value: String): String? {
        if (value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        if (uri.rawAuthority.isNullOrEmpty() || '@' in uri.rawAuthority) return null
        val url = value.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return url.toString()
    }

    fun fromAddress(value: String): String? {
        val address = value.trim()
        if (address.isEmpty() || value.any { it.isISOControl() || it == '\\' }) return null

        // Keep malformed address attempts out of search, including unsupported URI schemes.
        val firstWord = address.takeWhile { !it.isWhitespace() }
        val isAddress = "://" in address || '/' in firstWord ||
            (firstWord == address && (address.equals("localhost", ignoreCase = true) || address.any { it in ".:[]@" }))
        if (isAddress) {
            val candidate = if ("://" in address) address else "https://$address"
            return parse(candidate)
        }
        if ('@' in address || firstWord.substringBefore(':', "").lowercase() in forbiddenSchemes) return null

        return HttpUrl.Builder()
            .scheme("https")
            .host("www.google.com")
            .addPathSegment("search")
            .addQueryParameter("q", address)
            .build()
            .toString()
    }

    private val forbiddenSchemes = setOf("http", "https", "file", "content", "intent", "javascript", "data", "about")

    fun origin(value: String): String? {
        val uri = URI(parse(value) ?: return null)
        return "${uri.scheme}://${uri.rawAuthority}"
    }
}
