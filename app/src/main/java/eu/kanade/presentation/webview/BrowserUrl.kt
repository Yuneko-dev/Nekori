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

        val firstWord = address.takeWhile { !it.isWhitespace() }
        val scheme = firstWord.substringBefore(':', "").lowercase()
        val hostLike = firstWord == address && (address.equals("localhost", true) || address.any { it in ".:[]" })
        val candidate = when {
            address.startsWith("https://", true) || address.startsWith("http://", true) ->
                return parse(address.replace(" ", "%20"))
            "://" in address || scheme in forbiddenSchemes -> return null
            hostLike || '/' in firstWord -> "https://$address"
            else -> null
        }
        if (candidate != null) {
            parse(candidate)?.let { return it }
            // Keep credentials, query parameters and fragments from malformed links out of searches.
            if (address.any { it in "@?#" }) return null
        }
        // Search for terms like "@Composable", not addresses like "name@example.com".
        if ((1 until address.length).any { address[it] == '@' && !address[it - 1].isWhitespace() }) return null

        return HttpUrl.Builder()
            .scheme("https")
            .host("www.google.com")
            .addPathSegment("search")
            .addQueryParameter("q", address)
            .build()
            .toString()
    }

    private val forbiddenSchemes = setOf(
        "http", "https", "file", "content", "intent", "javascript", "data", "about",
        "tel", "sms", "smsto", "mailto", "ftp", "ssh",
    )

    fun origin(value: String): String? {
        val uri = URI(parse(value) ?: return null)
        return "${uri.scheme}://${uri.rawAuthority}"
    }
}
