package eu.kanade.tachiyomi.data.track.novelupdates

import eu.kanade.tachiyomi.data.database.models.Track
import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NovelUpdatesReadingStatusTest {
    private fun refresh(markup: String, code: Int = 200): Long = runBlocking {
        val tracker = spyk(NovelUpdates(100))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val statusRequest = request.method == "GET"
            if (statusRequest) {
                assertEquals("/series/", request.url.encodedPath)
                assertEquals("42", request.url.queryParameter("p"))
                assertEquals("fixture", request.header("Cookie"))
            } else {
                assertEquals("/wp-admin/admin-ajax.php", request.url.encodedPath)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (statusRequest) code else 200).message("fixture")
                .body((if (statusRequest) "<div class='sticon'>$markup</div>" else "{}").toResponseBody()).build()
        }.build()
        every { tracker.client } returns client
        every { tracker.getPassword() } returns "fixture"
        tracker.refresh(
            Track.create(100).apply {
                remote_id = 42
                status = 99
            },
        ).status
    }

    private fun link(id: String) = "<span class='sttitle'><a href='/reading-list/?list=$id'>List</a></span>"

    @Test
    fun `refresh maps known lists and treats custom lists as reading`() {
        val expected = listOf(
            NovelUpdates.READING,
            NovelUpdates.COMPLETED,
            NovelUpdates.PLAN_TO_READ,
            NovelUpdates.ON_HOLD,
            NovelUpdates.DROPPED,
            NovelUpdates.DROPPED,
            NovelUpdates.READING,
        )
        expected.forEachIndexed { id, status -> assertEquals(status, refresh(link(id.toString())), "list=$id") }
    }

    @Test
    fun `refresh retains status for unlisted malformed or unavailable pages`() {
        assertEquals(99L, refresh("<img src='/img/addme.png'>" + link("1")))
        assertEquals(99L, refresh(""))
        assertEquals(99L, refresh(link("bad")))
        assertEquals(99L, refresh(link("9".repeat(30))))
        assertEquals(99L, refresh(link("1"), 503))
    }
}
