// SPDX-License-Identifier: MIT
package com.preeternal.reactnativecookiemanager

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** Scope and bytes are produced together without touching CookieManager or the network. */
internal data class PreparedCookieWrite(
    val url: String,
    val header: String,
    val domain: String,
    val hostOnly: Boolean,
    val path: String,
)

internal fun cookieHttpUrl(url: String): HttpUrl {
    require(url.none { it <= ' ' || it == '\u007f' } && '\\' !in url) { INVALID_COOKIE_PREPARATION }
    require(url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
        INVALID_COOKIE_PREPARATION
    }
    val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    require(authority.isNotEmpty() && '@' !in authority) { INVALID_COOKIE_PREPARATION }
    val parsed = requireNotNull(url.toHttpUrlOrNull()) { INVALID_COOKIE_PREPARATION }
    require(parsed.username.isEmpty() && parsed.password.isEmpty()) { INVALID_COOKIE_PREPARATION }
    return parsed
}

internal fun prepareCookieSet(url: String, input: CookieSetData): PreparedCookieWrite {
    listOfNotNull(input.name, input.value, input.domain, input.path).forEach { scalar ->
        require(scalar.none { it < ' ' || it == '\u007f' || it == ';' }) { INVALID_COOKIE_PREPARATION }
    }
    require(input.name.isNotEmpty() && '=' !in input.name) { INVALID_COOKIE_PREPARATION }
    require(input.domain == null || input.domain.isNotBlank()) { INVALID_COOKIE_PREPARATION }
    return prepareCookieSetFromResponse(url, serializeCookieForSet(input))
}

internal fun prepareCookieSetFromResponse(url: String, header: String): PreparedCookieWrite {
    val parsedUrl = cookieHttpUrl(url)
    require(header.isNotEmpty() && header.none { (it < ' ' && it != '\t') || it == '\u007f' }) {
        INVALID_COOKIE_PREPARATION
    }
    // One Set-Cookie value. Semicolon attributes are not comma-separated cookies/Expires dates.
    val attributes = header.split(';').drop(1).map { it.trim() }.filter { it.isNotEmpty() }
    fun attributeName(value: String) = value.substringBefore('=').trim().lowercase(Locale.US)
    val domains = attributes.filter { attributeName(it) == "domain" }
    require(domains.size <= 1) { INVALID_COOKIE_PREPARATION }
    val parsed = requireNotNull(Cookie.parse(parsedUrl, header)) { INVALID_COOKIE_PREPARATION }
    if (domains.isNotEmpty()) {
        val declared = domains.single().substringAfter('=', "").trim()
        val host = declared.removePrefix(".")
        require(host.isNotEmpty() && !host.startsWith('.') && !host.endsWith('.')) {
            INVALID_COOKIE_PREPARATION
        }
        val canonical = try {
            HttpUrl.Builder().scheme(parsedUrl.scheme).host(host).build().host
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException(INVALID_COOKIE_PREPARATION)
        }
        // OkHttp may ignore an invalid Domain; never authorize host-only then forward that raw Domain.
        require(!parsed.hostOnly && parsed.domain == canonical) { INVALID_COOKIE_PREPARATION }
    }
    val partitioned = attributes.any { attributeName(it) == "partitioned" }
    require(!partitioned || (parsed.secure && parsedUrl.isHttps)) { INVALID_COOKIE_PREPARATION }
    require(!parsed.sameSite.equals("none", ignoreCase = true) || parsed.secure) { INVALID_COOKIE_PREPARATION }
    val known = setOf("domain", "path", "expires", "max-age", "secure", "httponly", "samesite")
    val canonicalHeader = buildString {
        append(parsed.toString())
        // Preserve unknown/provider security attributes (notably Partitioned), never strip them
        // into a weaker cookie. Only parsed known attributes and the canonical pair are rewritten.
        attributes.filter { attributeName(it) !in known }.forEach { append("; ").append(it) }
    }
    return PreparedCookieWrite(
        url = parsedUrl.toString(),
        header = canonicalHeader,
        domain = parsed.domain,
        hostOnly = parsed.hostOnly,
        path = parsed.path,
    )
}

private const val INVALID_COOKIE_PREPARATION = "Invalid cookie preparation"
