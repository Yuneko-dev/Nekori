// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Preeternal

package com.preeternal.reactnativecookiemanager

import java.net.HttpCookie
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

internal sealed interface CookieReadResult {
    data class Detailed(val headers: List<String>) : CookieReadResult

    data class Legacy(val header: String?) : CookieReadResult
}

internal data class ParsedCookie(
    val name: String,
    val value: String,
    val domain: String?,
    val path: String?,
    val expiresAt: Long?,
    val secure: Boolean?,
    val httpOnly: Boolean?,
    val sameSite: String?,
    val hostOnly: Boolean?,
)

internal fun readCookieHeaders(
    supportsDetailedRead: Boolean,
    detailedReader: () -> List<String>,
    legacyReader: () -> String?,
): CookieReadResult {
    if (supportsDetailedRead) {
        try {
            return CookieReadResult.Detailed(detailedReader())
        } catch (_: UnsupportedOperationException) {
            // The installed WebView is the final authority for feature support.
        }
    }

    return CookieReadResult.Legacy(legacyReader())
}

internal fun readCookieHeader(
    url: String,
    reader: (String) -> String?,
): String = reader(url).orEmpty()

internal fun parseCookieReadResult(
    result: CookieReadResult,
    parsedAtMillis: Long = System.currentTimeMillis(),
): List<ParsedCookie> {
    val headers = when (result) {
        is CookieReadResult.Detailed -> result.headers
        is CookieReadResult.Legacy -> result.header?.split(';') ?: emptyList()
    }
    val hasAttributes = result is CookieReadResult.Detailed

    return headers.flatMap { header ->
        if (header.isBlank()) {
            emptyList()
        } else {
            val cookies = HttpCookie.parse(header)
            require(!hasAttributes || cookies.size == 1) { "Invalid native cookie read" }
            cookies.map { cookie ->
                require(cookie.name.isNotEmpty()) { "Invalid native cookie read" }
                if (hasAttributes && DOMAIN_ATTRIBUTE.containsMatchIn(header)) {
                    require(!cookie.domain.isNullOrBlank()) { "Invalid native cookie domain metadata" }
                }
                ParsedCookie(
                    name = cookie.name,
                    value = cookie.value,
                    domain = if (hasAttributes) cookie.domain else null,
                    path = if (hasAttributes) cookie.path else null,
                    expiresAt = if (hasAttributes) {
                        expirationTime(header, parsedAtMillis, cookie.maxAge)
                    } else {
                        null
                    },
                    secure = if (hasAttributes) cookie.secure else null,
                    httpOnly = if (hasAttributes) cookie.isHttpOnly else null,
                    sameSite = if (hasAttributes) parseSameSiteAttribute(header) else null,
                    // GET_COOKIE_INFO serializes stored domains, including host-only domains.
                    // Parsing its always-present Domain as Set-Cookie would mislabel host-only.
                    hostOnly = if (hasAttributes) cookie.domain?.let { !it.startsWith('.') } else null,
                )
            }
        }
    }
}

internal fun parseSameSiteAttribute(header: String): String? =
    SAME_SITE_ATTRIBUTE.find(header)?.groupValues?.get(1)?.trim()?.lowercase(Locale.US)
        ?.takeIf { it == "lax" || it == "strict" || it == "none" }

private fun expirationTime(
    header: String,
    parsedAtMillis: Long,
    maxAgeSeconds: Long,
): Long? {
    val maxAgeAttribute = MAX_AGE_ATTRIBUTE.find(header)?.groupValues?.get(1)?.trim()
    if (maxAgeAttribute?.toLongOrNull() == null) {
        val expiresAttribute = EXPIRES_ATTRIBUTE.find(header)?.groupValues?.get(1)?.trim()
        parseExpires(expiresAttribute)?.let { return it }
    }

    if (maxAgeSeconds < 0) return null

    return try {
        Math.addExact(parsedAtMillis, Math.multiplyExact(maxAgeSeconds, 1000L))
    } catch (_: ArithmeticException) {
        null
    }
}

private fun parseExpires(value: String?): Long? {
    if (value.isNullOrEmpty()) return null

    return try {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("GMT")
        }.parse(value)?.time
    } catch (_: Exception) {
        null
    }
}

private val MAX_AGE_ATTRIBUTE =
    Regex("(?:^|;)\\s*max-age\\s*=\\s*([^;]*)", RegexOption.IGNORE_CASE)
private val EXPIRES_ATTRIBUTE =
    Regex("(?:^|;)\\s*expires\\s*=\\s*([^;]*)", RegexOption.IGNORE_CASE)
private val SAME_SITE_ATTRIBUTE =
    Regex("(?:^|;)\\s*samesite\\s*=\\s*([^;]*)", RegexOption.IGNORE_CASE)
private val DOMAIN_ATTRIBUTE = Regex(";\\s*domain\\s*(?:=|;|$)", RegexOption.IGNORE_CASE)
