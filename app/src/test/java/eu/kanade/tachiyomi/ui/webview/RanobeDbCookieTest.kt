package eu.kanade.tachiyomi.ui.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class RanobeDbCookieTest {
    @Test
    fun `extracts only the session cookie from a pasted cookie header`() {
        assertEquals("auth_session=abc==", normalizeRanobeDbCookie("lang=en; auth_session=abc==; theme=light"))
    }

    @Test
    fun `accepts a bare session value but rejects empty input and empty sessions`() {
        assertEquals("auth_session=abc", normalizeRanobeDbCookie(" abc "))
        assertNull(normalizeRanobeDbCookie("  "))
        assertNull(normalizeRanobeDbCookie("auth_session="))
    }
}
