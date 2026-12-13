package eu.kanade.tachiyomi.util.chapter

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ChapterRequestScopeTest {

    @Test
    fun `admission checks effective forwarded target before a cache or native call can be used`() {
        val checked = mutableListOf<String>()
        val scope = ChapterRequestScope(
            authorizeRemote = {
                checked += it
                check(!it.contains("denied"))
            },
            effectiveUrl = { it.replace("source.example", "denied.example") },
        )

        assertThrows<ChapterRequestDeniedException> { scope.authorize("https://source.example/image.png") }
        assertThrows<ChapterRequestDeniedException> {
            scope.newCall(OkHttpClient(), Request.Builder().url("https://source.example/image.png").build())
        }
        assertEquals(List(2) { "https://denied.example/image.png" }, checked)
    }

    @Test
    fun `ordinary resource access does not confer a document origin grant`() {
        val scope = ChapterRequestScope(
            authorizeRemote = {},
            isOriginAllowed = { it == "https://source.example" },
        )
        scope.authorize("https://images.example/cover.jpg")
        assertFalse(scope.allowsOrigin("https://images.example"))
        assertTrue(scope.allowsOrigin("https://source.example"))
        scope.close()
        assertThrows<ChapterRequestDeniedException> { scope.allowsOrigin("https://source.example") }
    }

    @Test
    fun `closing one document cancels only its active calls and rejects later admission`() {
        val client = OkHttpClient()
        val request = Request.Builder().url("https://source.example/resource").build()
        val first = ChapterRequestScope({})
        val other = ChapterRequestScope({})
        val owned = first.newCall(client, request)
        val independent = other.newCall(client, request)

        first.close()
        first.close()

        assertTrue(owned.isCanceled())
        assertFalse(independent.isCanceled())
        assertThrows<ChapterRequestDeniedException> { first.authorize(request.url.toString()) }
        other.close()
    }

    @Test
    fun `released calls do not remain in the document owner and denial diagnostics contain no secrets`() {
        val scope = ChapterRequestScope({})
        val call = scope.newCall(OkHttpClient(), Request.Builder().url("https://source.example/resource").build())
        scope.release(call)
        scope.close()
        assertFalse(call.isCanceled())

        val failure = assertThrows<ChapterRequestDeniedException> {
            ChapterRequestScope({ error("private-token-and-cookie") }).authorize("https://source.example/?secret=1")
        }
        assertFalse(failure.toString().contains("private-token"))
        assertFalse(failure.toString().contains("secret=1"))
    }
}
