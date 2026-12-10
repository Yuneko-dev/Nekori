package eu.kanade.tachiyomi.data.track.novelupdates

import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelUpdatesReadingListsTest {
    private fun lists(html: String, code: Int = 200): List<Pair<String, String>> = runBlocking {
        val tracker = spyk(NovelUpdates(100))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("/reading-list/", chain.request().url.encodedPath)
            assertEquals("fixture", chain.request().header("Cookie"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code)
                .message("fixture").body(html.toResponseBody()).build()
        }.build()
        every { tracker.client } returns client
        every { tracker.getPassword() } returns "fixture"
        tracker.getAvailableReadingLists()
    }

    @Test
    fun `menu wins over dropdown and ignores unrelated malformed and unnamed links`() {
        val html = """
            <div id="cssmenu"><ul><li>
            <a href="/other">Other</a><a href="/reading-list/?list=no">Bad</a>
            <a href="/reading-list/?list=4"> </a><a href="/reading-list/?list=12"> Later </a>
            <a href="/reading-list/?list=3">Now</a></li></ul></div>
            <div class="sticon"><select class="stmove"><option value="1">Ignored</option></select></div>
        """.trimIndent()
        assertEquals(listOf("12" to "Later", "3" to "Now"), lists(html))
    }

    @Test
    fun `dropdown fallback skips placeholders and blank names`() {
        val html = """
            <div class="sticon"><select class="stmove">
            <option value="">Empty</option><option value="---">Separator</option>
            <option value="Select...">Prompt</option><option value="3"> </option>
            <option value="8"> Saved </option></select></div>
        """.trimIndent()
        assertEquals(listOf("8" to "Saved"), lists(html))
    }

    @Test
    fun `failed request yields no lists`() {
        assertEquals(emptyList<Pair<String, String>>(), lists("", 503))
    }
}
