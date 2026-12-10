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

class NovelUpdatesSearchTest {
    @Test
    fun `search preserves result order and derives missing series metadata`() = runBlocking {
        val html = """
            <div class="search_main_box_nu"><div class="search_title"><a href="/series/main/">Main</a></div>
            <span id="sid42"></span><div class="search_img_nu"><img src="/main.jpg"></div>
            <div class="search_body_nu">First ... more>> <span class="testhide">second &lt;&lt;less</span></div>
            <div class="search_genre">completed</div></div>
            <div class="search_main_box_nu"><span class="search_title"><a href="/series/abcdef/">Other</a></span>
            <span id="sid999999999999999999999"></span><div class="search_img_nu"><img src="https://example.org/o"></div>
            <div class="search_genre">ongoing</div></div><div class="search_main_box_nu"><span id="sidBad"></span></div>
            <div class="search_main_box_nu"><a class="unused"></a></div>
        """.trimIndent()
        val tracker = spyk(NovelUpdates(100))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("two words", chain.request().url.queryParameter("sh"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(html.toResponseBody()).build()
        }.build()
        every { tracker.client } returns client
        every { tracker.getPassword() } returns "fixture"
        val results = tracker.search("two words")
        assertEquals(listOf("Main", "Other", "", ""), results.map { it.title })
        assertEquals(listOf(42L, kotlin.math.abs("abcdef".hashCode().toLong()), 0L, 0L), results.map { it.remote_id })
        assertEquals(listOf("Completed", "Ongoing", "", ""), results.map { it.publishing_status })
        assertEquals("First second", results.first().summary)
        assertEquals("https://www.novelupdates.com/main.jpg", results.first().cover_url)
        assertEquals("https://example.org/o", results[1].cover_url)
    }
}
