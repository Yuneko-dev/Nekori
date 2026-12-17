package eu.kanade.tachiyomi.network

import eu.kanade.tachiyomi.network.interceptor.ForwardedOriginHost
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

// Transfer headers describe OkHttp's response, not the decoded body; WebView drops the image on a stale one.
val DROPPED_RESPONSE_HEADERS: Set<String> = setOf(
    "content-encoding",
    "content-length",
    "transfer-encoding",
    "connection",
    "keep-alive",
    "set-cookie",
    "content-type",
)

fun forwardedHeaders(headers: Headers): Map<String, String> =
    headers.names()
        .filter { it.lowercase() !in DROPPED_RESPONSE_HEADERS }
        .associateWith { headers.values(it).joinToString(", ") }

// Headers that carry no credentials: OkHttp's own, conditional requests, and the ones the viewer sets.
val PLAIN_REQUEST_HEADERS: Set<String> = setOf(
    "accept",
    "accept-encoding",
    "accept-language",
    "connection",
    "host",
    "if-modified-since",
    "if-none-match",
    "referer",
    "user-agent",
)

// Same site as the source (subdomains included), so its images keep the source's own client and headers.
// Sites are compared by Public Suffix List domain; without one, only the source host and its subdomains match.
fun isSourceHost(
    host: String,
    sourceHost: String?,
    registrableDomain: (String) -> String? = ::publicSuffixDomain,
): Boolean {
    if (sourceHost.isNullOrBlank()) return false
    // www. is kept: on a shared suffix such as github.io, stripping it would widen the source to every tenant.
    val a = host.trim().trimEnd('.').lowercase()
    val b = sourceHost.trim().trimEnd('.').lowercase()
    if (a == b || a.endsWith(".$b")) return true
    val domain = registrableDomain(b) ?: return false
    return registrableDomain(a) == domain
}

private fun publicSuffixDomain(host: String): String? =
    runCatching { HttpUrl.Builder().scheme("https").host(host).build().topPrivateDomain() }.getOrNull()

// For clients that follow redirects: OkHttp only drops Authorization on a new host, so a source's own
// headers (keys, cookies) are removed here before they reach another site.
object CrossSiteRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.call().request()
        val request = chain.request()
        val expectedHost = request.tag(ForwardedOriginHost::class.java)?.host ?: original.url.host
        if (isSourceHost(request.url.host, expectedHost)) return chain.proceed(request)
        val builder = request.newBuilder()
        original.headers.names()
            .filter { it.lowercase() !in PLAIN_REQUEST_HEADERS && request.header(it) == original.header(it) }
            .forEach(builder::removeHeader)
        return chain.proceed(builder.build())
    }
}
