package com.preeternal.reactnativecookiemanager

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttp
import org.junit.Before
import org.junit.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CookiePreparationLogicTest {
    private val url = "https://sub.example.com/books/chapter"

    @Before
    fun initializeOkHttp() {
        OkHttp.initialize(RuntimeEnvironment.getApplication())
    }

    private fun input(
        value: String = "value",
        domain: String? = null,
        path: String? = null,
        maxAge: Long? = null,
    ) = CookieSetData("key", value, domain, path, null, maxAge, false, false, null)

    @Test
    fun `omitted Domain remains host-only and actual default path is returned`() {
        val prepared = prepareCookieSet(url, input())
        assertTrue(prepared.hostOnly)
        assertEquals("sub.example.com", prepared.domain)
        assertEquals("/books", prepared.path)
        assertFalse(prepared.header.contains("domain=", ignoreCase = true))
    }

    @Test
    fun `parent Domain is explicitly reported for authorization before mutation`() {
        val prepared = prepareCookieSet(url, input(domain = ".EXAMPLE.com", path = "/"))
        assertFalse(prepared.hostOnly)
        assertEquals("example.com", prepared.domain)
        assertEquals("/", prepared.path)
        assertEquals(prepared.domain, Cookie.parse(prepared.url.toHttpUrl(), prepared.header)?.domain)
    }

    @Test
    fun `foreign public-suffix duplicate and ignored malformed Domain fail safely`() {
        for (header in listOf(
            "a=b; Domain=evil.com",
            "a=b; Domain=com",
            "a=b; Domain=example.com; Domain=sub.example.com",
            "a=b; Domain=",
            "a=b; Domain=example.com.",
            "a=b; Domain=..example.com",
            "a=b; Domain=bad/host",
        )) {
            assertThrows(IllegalArgumentException::class.java) { prepareCookieSetFromResponse(url, header) }
        }
    }

    @Test
    fun `object delimiter and control injection cannot introduce another attribute`() {
        for (value in listOf("x; Domain=example.com", "x\r\ny", "x\u0000y")) {
            assertThrows(IllegalArgumentException::class.java) { prepareCookieSet(url, input(value = value)) }
            assertThrows(IllegalArgumentException::class.java) { prepareCookieSet(url, input(path = value)) }
        }
    }

    @Test
    fun `Expires commas and empty value deletion remain a single prepared cookie`() {
        val prepared = prepareCookieSetFromResponse(
            url,
            "key=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/; HttpOnly; Secure; SameSite=Strict",
        )
        val cookie = requireNotNull(Cookie.parse(prepared.url.toHttpUrl(), prepared.header))
        assertEquals("", cookie.value)
        assertTrue(cookie.httpOnly)
        assertTrue(cookie.secure)
        assertEquals("Strict", cookie.sameSite)
        assertEquals(Long.MIN_VALUE, cookie.expiresAt)
        assertTrue(prepared.hostOnly)
    }

    @Test
    fun `partition and unknown provider attributes are preserved rather than weakened`() {
        val prepared = prepareCookieSetFromResponse(url, "key=value; Secure; Partitioned; Priority=High; FutureFlag")
        assertTrue(prepared.header.contains("; Partitioned"))
        assertTrue(prepared.header.contains("; Priority=High"))
        assertTrue(prepared.header.contains("; FutureFlag"))
        assertThrows(IllegalArgumentException::class.java) {
            prepareCookieSetFromResponse(url, "key=value; Partitioned")
        }
        assertThrows(IllegalArgumentException::class.java) {
            prepareCookieSetFromResponse(url, "key=value; SameSite=None")
        }
    }

    @Test
    fun `unsafe URLs and raw control characters are rejected without side effects`() {
        for (target in listOf(
            "file:///private",
            "https://user:password@example.com/",
            "https://@example.com/",
            "https:/example.com",
            " https://example.com",
        )) {
            assertThrows(IllegalArgumentException::class.java) { prepareCookieSetFromResponse(target, "a=b") }
        }
        assertThrows(IllegalArgumentException::class.java) { prepareCookieSetFromResponse(url, "a=b\nDomain=evil.com") }
    }

    @Test
    fun `IP IDN and empty values use native canonical parsing without fake domains`() {
        val ipv6 = prepareCookieSetFromResponse("https://[::1]:8443/a", "a=")
        assertEquals("::1", ipv6.domain)
        assertTrue(ipv6.hostOnly)
        val idn = prepareCookieSetFromResponse("https://bücher.example/a", "a=b")
        assertEquals("xn--bcher-kva.example", idn.domain)
    }

    @Test
    fun `header-only reads expose no invented attributes and keep legitimate empty values`() {
        val cookies = parseCookieReadResult(CookieReadResult.Legacy("a=; b=two"))
        assertEquals(listOf("", "two"), cookies.map { it.value })
        cookies.forEach {
            assertNull(it.domain)
            assertNull(it.path)
            assertNull(it.hostOnly)
            assertNull(it.secure)
            assertNull(it.httpOnly)
        }
    }

    @Test
    fun `detailed reads preserve duplicate names and actual stored scope`() {
        val cookies = parseCookieReadResult(
            CookieReadResult.Detailed(
                listOf(
                    "a=parent; Domain=.example.com; Path=/; HttpOnly",
                    "a=child; Domain=sub.example.com; Path=/books",
                ),
            ),
        )
        assertEquals(listOf("a", "a"), cookies.map { it.name })
        assertEquals(listOf(".example.com", "sub.example.com"), cookies.map { it.domain })
        assertEquals(listOf(false, true), cookies.map { it.hostOnly })
        assertThrows(IllegalArgumentException::class.java) {
            parseCookieReadResult(CookieReadResult.Detailed(listOf("not a cookie")))
        }
    }
}
